"""Local BGE inference only. The parent owns storage, identity, ranking and timeouts."""
import base64
import hashlib
import json
import os
from pathlib import Path
import sys

PREFIX = "为这个句子生成表示以用于检索相关文章："
MAX_LINE = 65536
DIM = 512


def fingerprint(lock):
    hashes = {file["name"]: file["sha256"] for file in lock["files"]}
    fields = ("office-bge/1", lock["treeSha256"], hashes["model_quantized.onnx"],
              hashes["tokenizer.json"], PREFIX, "document-prefix=none", "text=identity-utf8",
              "tokens=512", "pool=CLS", "norm=L2", "float32-le:512", "md-1")
    return hashlib.sha256("\n".join(fields).encode("utf-8")).hexdigest()


def load():
    from semantic_install import verify_component

    component = Path(os.environ["LOCALAPPDATA"]) / "SharedKnowledgeWiki/office-local/semantic/bge-zh-v1"
    lock = verify_component(component)
    # Only import extension modules after verifying the entire offline component.
    sys.path.insert(0, str(component / "deps"))
    os.environ.update(HF_HUB_OFFLINE="1", HF_HUB_DISABLE_TELEMETRY="1",
                      TOKENIZERS_PARALLELISM="false", OPENBLAS_NUM_THREADS="1", OMP_NUM_THREADS="1")
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer

    ort.disable_telemetry_events()
    settings = ort.SessionOptions()
    settings.intra_op_num_threads = 2
    settings.inter_op_num_threads = 1
    for pool in ("intra_op", "inter_op"):
        settings.add_session_config_entry(f"session.{pool}.allow_spinning", "0")
    tokenizer = Tokenizer.from_file(str(component / "tokenizer.json")).compile()
    model = ort.InferenceSession(str(component / "model_quantized.onnx"), sess_options=settings,
                                 providers=["CPUExecutionProvider"])
    if model.get_providers() != ["CPUExecutionProvider"]:
        raise RuntimeError("UNEXPECTED_PROVIDER")
    names = [item.name for item in model.get_inputs()]

    def encode(text):
        encoded = tokenizer.encode(text)
        if not 2 <= len(encoded.ids) <= 512:
            raise OverflowError("INPUT_TOO_LONG")
        values = {"input_ids": encoded.ids, "attention_mask": encoded.attention_mask,
                  "token_type_ids": encoded.type_ids}
        feeds = {name: np.asarray([values[name]], dtype=np.int64) for name in names}
        output = model.run(["last_hidden_state"], feeds)[0][0, 0]
        magnitude = np.linalg.norm(output)
        if output.shape != (DIM,) or not np.isfinite(magnitude) or magnitude <= 0:
            raise RuntimeError("INVALID_VECTOR")
        return base64.b64encode((output / magnitude).astype("<f4").tobytes()).decode("ascii")

    return fingerprint(lock), encode


def send(data):
    line = json.dumps(data, separators=(",", ":"), ensure_ascii=True).encode("ascii")
    if len(line) > MAX_LINE:
        raise ValueError("RESPONSE_TOO_LARGE")
    sys.stdout.buffer.write(line + b"\n")
    sys.stdout.buffer.flush()


def main():
    try:
        profile, encode = load()
    except Exception as error:
        code = getattr(error, "code", "")
        send({"error": code if code in ("MODEL_MISSING", "MODEL_INVALID") else "MODEL_LOAD_FAILED"})
        return 1
    send({"ready": True, "profile": profile, "dim": DIM})
    while True:
        raw = sys.stdin.buffer.readline(MAX_LINE + 1)
        if not raw:
            return 0
        if len(raw) > MAX_LINE or not raw.endswith(b"\n"):
            return 2
        req = json.loads(raw)
        op, texts, number = req["op"], req["texts"], req["id"]
        if (set(req) != {"id", "profile", "op", "texts"} or req["profile"] != profile
                or type(number) is not int or number < 1 or op not in ("query", "documents")
                or not isinstance(texts, list) or not 1 <= len(texts) <= (1 if op == "query" else 8)
                or not all(isinstance(t, str) and t.strip() and len(t.encode("utf-8")) <= 4096 for t in texts)):
            return 2
        reply = {"id": number, "profile": profile, "dim": DIM}
        try:
            reply["vectors"] = [encode(PREFIX + t if op == "query" else t) for t in texts]
        except OverflowError:
            reply["error"] = "INPUT_TOO_LONG"
        except Exception:
            send({**reply, "error": "INFERENCE_FAILED"})
            return 1
        send(reply)


if __name__ == "__main__":
    try:
        code = main()
    except Exception:
        # Never emit text, vectors or exception details on protocol or pipe failure.
        code = 2
    sys.exit(code)
