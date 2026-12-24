package wiki.service.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/** A single, lazily warmed CPU encoder. No requests or model waits hold a Wiki store lock. */
public final class LocalEncoder implements AutoCloseable {
    // semantic_worker.fingerprint(lock) binds the tree, model, tokenizer, input rules and md-1 splitter.
    public static final String PROFILE = "171ba6da72abeaaa066ec82b7587d3856bf80c60641ccc98fe4e0391f11ce8b7";
    private static final int DIM = 512, MAX_LINE = 65_536;
    private static final Set<String> ENV = Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP",
            "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE");
    private final Path agent, local, component;
    private final ObjectMapper mapper;
    private final ReentrantLock channel = new ReentrantLock(true);
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "office-encoder-stdio");
        t.setDaemon(true);
        return t;
    });
    private Worker worker;
    private boolean closed;
    private String failure = "";
    private int failures;
    private long retryAt;
    private long sequence;

    private static final class Worker {
        volatile Process process;
        CompletableFuture<Void> ready;
    }

    public LocalEncoder(Path app, Path root, ObjectMapper mapper) {
        this.agent = app.toAbsolutePath().resolve("agent");
        this.local = root.toAbsolutePath().getParent().getParent();
        this.component = root.resolve("semantic/bge-zh-v1");
        this.mapper = mapper;
    }

    public boolean installed() {
        return Files.isDirectory(component, LinkOption.NOFOLLOW_LINKS);
    }

    public synchronized String state() {
        if (closed) return "CLOSED";
        if (!installed()) return "NOT_INSTALLED";
        if (worker != null && worker.ready.isDone() && !worker.ready.isCompletedExceptionally()) {
            if (worker.process.isAlive()) return "READY";
            fail(worker, "WORKER_EXITED");
        }
        if (worker != null) return "WARMING";
        return !failure.isEmpty() && System.nanoTime() < retryAt ? "FAILED" : "COLD";
    }

    public synchronized String failure() {
        return installed() ? failure : "MODEL_MISSING";
    }

    public synchronized void retry() {
        failure = "";
        retryAt = 0;
        failures = 0;
    }

    public List<float[]> documents(List<String> texts) {
        return encode(texts, false);
    }

    public float[] query(String text) {
        return encode(List.of(text), true).get(0);
    }

    private List<float[]> encode(List<String> texts, boolean query) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(query ? 2500 : 60_000);
        if (texts == null || texts.isEmpty() || texts.size() > 8) throw error("INVALID_BATCH");
        for (String s : texts) {
            if (s == null || s.isBlank()) throw error("EMPTY_INPUT");
            if (s.getBytes(StandardCharsets.UTF_8).length > 4096) throw error("INPUT_TOO_LONG");
        }
        Worker w = readyOrStart();
        Future<List<float[]>> task = null;
        boolean acquired = false;
        try {
            // A first interactive timeout must not cancel a useful background warm-up.
            w.ready.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            acquired = channel.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (!acquired || System.nanoTime() >= deadline) throw error("ENCODER_BUSY");
            synchronized (this) {
                if (worker != w || closed) throw error("WORKER_EXITED");
                long id = ++sequence;
                task = io.submit(() -> exchange(w.process, id, texts, query));
            }
            return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            if (task == null) throw error("MODEL_WARMING");
            fail(w, "ENCODER_TIMEOUT");
            throw error("ENCODER_TIMEOUT");
        } catch (InterruptedException interrupted) {
            if (task != null) fail(w, "ENCODER_INTERRUPTED");
            Thread.currentThread().interrupt();
            throw error("ENCODER_INTERRUPTED");
        } catch (ExecutionException rejected) {
            String reason = code(rejected.getCause());
            if (!reason.equals("INPUT_TOO_LONG")) fail(w, reason);
            throw error(reason);
        } finally {
            if (acquired) channel.unlock();
        }
    }

    private synchronized Worker readyOrStart() {
        String status = state();
        if (closed) throw error("ENCODER_CLOSED");
        if ("NOT_INSTALLED".equals(status)) throw error("MODEL_MISSING");
        if ("FAILED".equals(status)) throw error(failure);
        if (worker != null) return worker;
        Worker w = new Worker();
        worker = w;
        w.ready = CompletableFuture.runAsync(() -> start(w), io).orTimeout(45, TimeUnit.SECONDS);
        w.ready.whenComplete((unused, rejected) -> {
            if (rejected != null) fail(w, code(rejected));
        });
        return w;
    }

    private void start(Worker w) {
        ProcessBuilder pb = new ProcessBuilder(agent.resolve("python.exe").toString(), "-B", "-X", "utf8",
                agent.resolve("semantic_worker.py").toString()).directory(agent.toFile());
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeIf(k -> !ENV.contains(k.toUpperCase(Locale.ROOT)));
        pb.environment().put("LOCALAPPDATA", local.toString());
        try {
            Process p = pb.start();
            synchronized (this) {
                if (closed || worker != w) {
                    p.destroyForcibly();
                    throw error("ENCODER_CLOSED");
                }
                w.process = p;
            }
            JsonNode reply = read(p.getInputStream());
            if (!reply.path("ready").asBoolean(false) || !validHeader(reply)) {
                throw error(switch (reply.path("error").asText()) {
                    case "MODEL_MISSING" -> "MODEL_MISSING";
                    case "MODEL_INVALID" -> "MODEL_INVALID";
                    case "MODEL_LOAD_FAILED" -> "MODEL_LOAD_FAILED";
                    default -> "MODEL_PROFILE_MISMATCH";
                });
            }
            synchronized (this) { if (worker == w) retry(); }
        } catch (IOException failed) {
            throw error("WORKER_START_FAILED");
        }
    }

    private List<float[]> exchange(Process p, long id, List<String> texts, boolean query) throws IOException {
        byte[] request = mapper.writeValueAsBytes(Map.of("id", id, "profile", PROFILE,
                "op", query ? "query" : "documents", "texts", texts));
        if (request.length >= MAX_LINE) throw error("INPUT_TOO_LONG");
        var pipe = p.getOutputStream();
        pipe.write(request);
        pipe.write('\n');
        pipe.flush();
        JsonNode response = read(p.getInputStream());
        if (!validHeader(response) || !response.path("id").isIntegralNumber() || response.path("id").longValue() != id)
            throw error("INVALID_RESPONSE");
        if (response.has("error"))
            throw error("INPUT_TOO_LONG".equals(response.path("error").asText()) ? "INPUT_TOO_LONG" : "INFERENCE_FAILED");
        JsonNode vectors = response.path("vectors");
        if (!vectors.isArray() || vectors.size() != texts.size()) throw error("INVALID_RESPONSE");
        var result = new ArrayList<float[]>(texts.size());
        for (JsonNode vector : vectors) {
            if (!vector.isTextual()) throw error("INVALID_VECTOR");
            byte[] bytes = Base64.getDecoder().decode(vector.textValue());
            if (bytes.length != DIM * Float.BYTES) throw error("INVALID_VECTOR");
            float[] value = new float[DIM];
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(value);
            double norm = 0;
            for (float v : value) norm += (double) v * v;
            if (!Double.isFinite(norm) || Math.abs(norm - 1) > 0.0001) throw error("INVALID_VECTOR");
            result.add(value);
        }
        return result;
    }

    private static boolean validHeader(JsonNode reply) {
        return PROFILE.equals(reply.path("profile").asText()) && reply.path("dim").asInt() == DIM;
    }

    private JsonNode read(InputStream pipe) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int i = 0; i < MAX_LINE; i++) {
            int b = pipe.read();
            if (b < 0) throw error("WORKER_EXITED");
            if (b == '\n') return mapper.readTree(line.toByteArray());
            line.write(b);
        }
        throw error("INVALID_RESPONSE");
    }

    private static IllegalStateException error(String code) { return new IllegalStateException(code); }

    private static String code(Throwable failure) {
        while (failure instanceof java.util.concurrent.CompletionException) failure = failure.getCause();
        if (failure instanceof TimeoutException) return "ENCODER_TIMEOUT";
        if (failure instanceof IllegalStateException && String.valueOf(failure.getMessage()).matches("[A-Z_]{2,64}"))
            return failure.getMessage();
        return "WORKER_IO_FAILED";
    }

    private synchronized void fail(Worker expected, String reason) {
        if (worker != expected) return;
        worker = null;
        failure = reason;
        retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L << Math.min(6, ++failures));
        if (expected.process != null) expected.process.toHandle().destroyForcibly();
    }

    @Override public synchronized void close() {
        closed = true;
        if (worker != null) fail(worker, "ENCODER_CLOSED");
        io.shutdownNow();
    }
}
