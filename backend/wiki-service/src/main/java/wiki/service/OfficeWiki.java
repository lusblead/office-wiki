package wiki.service;

import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import wiki.windows.WindowsAcl;

/** Office edition: one Windows user, one independent local database, no scheduled jobs. */
public final class OfficeWiki {
    private static final String TITLE = "Office Wiki";
    private static final AtomicLong openedUntil = new AtomicLong();
    private static volatile OfficeWiki desktop;
    final JPanel panel = new JPanel(new BorderLayout(0, 12));
    final JButton open = new JButton("打开工作台"), codex = new JButton("连接 Codex");
    final JButton allow = new JButton("允许连接"), reject = new JButton("拒绝");
    final JLabel heading = new JLabel(TITLE), info = new JLabel("正在启动本地知识库…");
    private final JPanel buttons = new JPanel(new GridLayout(1, 2, 12, 0));
    private CompletableFuture<Boolean> pending;
    private URI address;
    private boolean configured;
    private boolean changing;

    static Path root() throws IOException {
        String home = System.getenv("LOCALAPPDATA");
        if (home == null || home.isBlank() || !Path.of(home).isAbsolute() || home.startsWith("\\\\"))
            throw new IOException("LOCALAPPDATA");
        Path dir = Path.of(home, "SharedKnowledgeWiki", "office-local").normalize();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) WindowsAcl.rejectReparsePoint(p);
        }
        return dir;
    }

    static ServletWebServerApplicationContext start() throws IOException {
        return start(false, "");
    }

    private static ServletWebServerApplicationContext start(boolean headless, String restoreId) throws IOException {
        Path dir = root();
        Files.createDirectories(dir);
        WindowsAcl.restrictToCurrentUserAndSystem(dir);
        var app = new SpringApplication(SharedWikiServiceApplication.class);
        app.setHeadless(headless);
        return (ServletWebServerApplicationContext) app.run(
            "--spring.config.location=classpath:/application.yaml", "--spring.main.banner-mode=off",
            "--server.address=127.0.0.1", "--server.port=0",
            "--shared-wiki.personal-root=" + dir, "--shared-wiki.environment=personal",
            "--shared-wiki.credential-target-prefix=SharedKnowledgeWiki.Personal/office-local/",
            "--shared-wiki.runtime-directory=" + dir.resolve("runtime"),
            "--shared-wiki.data-directory=" + dir.resolve("data"),
            "--shared-wiki.database-file=shared-wiki.db", "--shared-wiki.restore-backup-id=" + restoreId,
            "--shared-wiki.cli-headless=" + headless,
            "--shared-wiki.workbench.enabled=true", "--shared-wiki.workbench.write-enabled=true");
    }

    OfficeWiki() {
        panel.setBorder(new EmptyBorder(22, 24, 24, 24));
        panel.setBackground(Color.WHITE);
        heading.setFont(new Font("Segoe UI", Font.BOLD, 25));
        heading.setForeground(new Color(23, 69, 59));
        info.setForeground(new Color(53, 73, 69));
        info.setPreferredSize(new Dimension(380, 52));
        buttons.setOpaque(false);
        buttons.setPreferredSize(new Dimension(380, 40));
        for (JButton button : List.of(open, codex, allow, reject)) {
            button.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 15));
            button.setToolTipText(button.getText());
        }
        panel.add(heading, BorderLayout.NORTH);
        panel.add(info, BorderLayout.CENTER);
        panel.add(buttons, BorderLayout.SOUTH);
        buttons.add(open); buttons.add(codex);
        open.setEnabled(false); codex.setEnabled(false);
        open.addActionListener(e -> browse());
        codex.addActionListener(e -> configure());
        allow.addActionListener(e -> respond(true));
        reject.addActionListener(e -> respond(false));
        desktop = this;
    }

    void ready(int port, boolean connected) {
        address = URI.create("http://127.0.0.1:" + port + "/ui/");
        configured = connected;
        showHome(null);
    }

    private void showHome(String message) {
        heading.setText(TITLE);
        info.setText(message != null ? message : configured
                ? "<html>已配置 Codex 只读检索。<br>使用期间请保留此窗口，可以最小化。</html>"
                : "<html>工作台和笔记保存在这台电脑上。<br>可选接入 Codex，允许它搜索和阅读已发布的页面。</html>");
        buttons.removeAll();
        buttons.add(open); buttons.add(codex);
        codex.setText(configured ? "断开 Codex" : "连接 Codex");
        codex.setToolTipText(configured ? "移除由本程序添加的 Codex 配置" : "设置本机办公库只读检索");
        open.setEnabled(!changing); codex.setEnabled(!changing);
        buttons.revalidate(); buttons.repaint();
    }

    private void browse() {
        arm();
        try { Desktop.getDesktop().browse(address); }
        catch (Exception failure) { info.setText("<html>请在浏览器打开此地址<br>" + address + "</html>"); }
    }

    void arm() {
        openedUntil.set(System.currentTimeMillis() + 90_000);
    }

    // The digits identify a browser request, never a password. A local click is mandatory.
    static boolean approve(String digits) {
        OfficeWiki ui = desktop;
        if (ui == null || openedUntil.getAndSet(0) <= System.currentTimeMillis()) return false;
        var answer = new CompletableFuture<Boolean>();
        SwingUtilities.invokeLater(() -> {
            if (answer.isDone() || ui.pending != null || ui.changing) { answer.complete(false); return; }
            ui.pending = answer;
            ui.heading.setText(digits.substring(0, 3) + "  " + digits.substring(3));
            ui.info.setText("<html>请和刚打开的浏览器核对这六位数字。<br>数字相同才允许连接，其他请求请拒绝。</html>");
            ui.buttons.removeAll(); ui.buttons.add(ui.allow); ui.buttons.add(ui.reject);
            ui.buttons.revalidate(); ui.buttons.repaint();
            if (SwingUtilities.getWindowAncestor(ui.panel) instanceof JFrame owner) {
                owner.setState(Frame.NORMAL); owner.toFront();
            }
        });
        try { return answer.get(90, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (ExecutionException | TimeoutException e) { return false; }
        finally {
            answer.complete(false);
            SwingUtilities.invokeLater(() -> { if (ui.pending == answer) ui.respond(false); });
        }
    }

    private void respond(boolean approved) {
        if (pending == null) return;
        boolean accepted = pending.complete(approved) && approved;
        pending = null;
        showHome(accepted ? null : "未允许连接。需要时请重新打开工作台。");
    }

    static String agent(String script, String... args) throws Exception {
        Path exe = Path.of(System.getProperty("jpackage.app-path"));
        Path agent = exe.resolveSibling("agent");
        var p = new ProcessBuilder(agent.resolve("python.exe").toString(), "-B", "-X", "utf8", agent.resolve(script).toString());
        p.command().addAll(List.of(args));
        p.directory(agent.toFile());
        p.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process proc = p.start();
        if (!proc.waitFor(60, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new IOException("TIMEOUT");
        }
        String code = new String(proc.getInputStream().readNBytes(128), StandardCharsets.US_ASCII).strip();
        if (!code.matches("[A-Z_]{2,80}")) throw new IOException("AGENT_UNAVAILABLE");
        if (proc.exitValue() != 0) throw new IOException(code);
        return code;
    }

    static boolean connect(boolean enable) throws Exception {
        if (enable) {
            String result = agent("office_agent.py", "enroll", root().toString(), Long.toString(ProcessHandle.current().pid()));
            if (!"OFFICE_READONLY_READY".equals(result)) throw new IOException("ENROLLMENT_FAILED");
        }
        String state = agent("connect_codex.py", enable ? "connect" : "disconnect");
        if (!state.equals(enable ? "CONNECTED" : "DISCONNECTED")) throw new IOException("CODEX_CONFIG_IO");
        return enable;
    }

    private void configure() {
        boolean enable = !configured;
        String prompt = enable
                ? "向当前用户的 Codex 配置添加 office_wiki？\nCodex 将能搜索、阅读整个办公库的已发布页面。\n检索到的内容可能发送给所用模型，请先确认符合单位规定。"
                : "从 Codex 配置中移除 office_wiki？\n请重启 Codex 以结束已有连接。笔记和本地只读身份会保留。";
        if (JOptionPane.showConfirmDialog(panel, prompt, TITLE, JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        openedUntil.set(0);
        changing = true;
        showHome(enable ? "正在验证只读权限并接入 Codex…" : "正在断开 Codex…");
        new SwingWorker<Boolean,Void>() {
            protected Boolean doInBackground() throws Exception { return connect(enable); }
            protected void done() {
                changing = false;
                try {
                    configured = get();
                    showHome((configured ? "已配置只读检索" : "已移除接入配置") + "，请重启 Codex。");
                } catch (Exception e) {
                    String code = e.getCause() == null ? "" : String.valueOf(e.getCause().getMessage());
                    if (!code.matches("[A-Z_]{2,80}")) code = "AGENT_UNAVAILABLE";
                    String tip = code.startsWith("CODEX_CONFIG") ? "请检查 Codex 配置格式、权限和同名条目。" : "请检查程序是否完整，以及本机凭据是否可用。";
                    showHome("<html>接入操作未完成 · " + code + "<br>" + tip + "</html>");
                }
            }
        }.execute();
    }

    static String startupError(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            String reason = String.valueOf(t.getMessage());
            if (reason.contains("already running")) return "办公库已经运行，请从任务栏打开 Office Wiki 窗口。";
            if (reason.contains("administrator") || reason.contains("credential"))
                return "无法核对 Windows 凭据。请使用建库时的账户，保留现有数据。";
            if (reason.contains("ACL") || reason.contains("owner") || reason.contains("owned") || reason.contains("reparse"))
                return "无法建立私有目录。请用普通用户运行，并检查本地目录权限。";
        }
        return "无法启动。请检查程序是否完整、本地空间和用户目录权限。";
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.net.preferIPv4Stack", "true");
        if (args.length > 0 && "--headless".equals(args[0])) {
            if (args.length != 1 && !(args.length == 3 && "--restore".equals(args[1])
                    && args[2].matches("human-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))) {
                System.exit(2);
            }
            try {
                start(true, args.length == 3 ? args[2] : "");
            } catch (Exception failure) {
                System.exit(1);
            }
            return;
        }
        // Optional local startup check. Never approves a browser or enrolls an identity.
        if (args.length == 1 && "--check".equals(args[0])) {
            try (var context = start()) {
                if (context.getWebServer().getPort() <= 0 ||
                        OfficeWiki.class.getResource("/static/ui/index.html") == null ||
                        !"AGENT_READY".equals(agent("office_agent.py", "check"))) {
                    throw new IOException("Incomplete distribution");
                }
            } catch (Exception failure) {
                System.exit(1);
            }
            return;
        }
        if (args.length != 0) System.exit(2);
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        UIManager.put("Label.font", new Font("Microsoft YaHei UI", Font.PLAIN, 14));
        SwingUtilities.invokeAndWait(() -> {
            OfficeWiki ui = new OfficeWiki();
            JFrame frame = new JFrame(TITLE);
            frame.setContentPane(ui.panel);
            frame.pack(); frame.setResizable(false); frame.setLocationRelativeTo(null);
            frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
            frame.addWindowListener(new WindowAdapter() {
                public void windowClosing(WindowEvent e) {
                    if (ui.changing) return;
                    if (ui.address != null && JOptionPane.showConfirmDialog(frame,
                            "退出后，工作台和检索将停止。请先发布需要保留的草稿。", TITLE,
                            JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
                    ui.respond(false);
                    frame.dispose();
                    new Thread(() -> System.exit(0), "office-shutdown").start();
                }
            });
            frame.setVisible(true);
        });
        try {
            var context = start();
            int port = context.getWebServer().getPort();
            boolean connected = false;
            try { connected = agent("connect_codex.py","status").equals("CONNECTED"); }
            catch (Exception unavailable) {
                SwingUtilities.invokeLater(() -> {
                    desktop.ready(port, false);
                    desktop.showHome("本地库可用。未能读取 Codex 配置，请检查接入设置。");
                });
                return;
            }
            boolean state = connected;
            SwingUtilities.invokeLater(() -> desktop.ready(port, state));
        } catch (Exception failure) {
            SwingUtilities.invokeLater(() -> desktop.info.setText("<html>" + startupError(failure) + "</html>"));
        }
    }
}

