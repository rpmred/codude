"""Run the installed JVM worker against the actual TLS service and a scripted chat endpoint."""
import http.server
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import threading
import time
import urllib.request

root = Path(os.environ["MIKA_SWARM_TEST_DIR"])
owner = dict(line.split("=", 1) for line in (root / "owner").read_text().splitlines())
url = (root / "url").read_text().strip()
context = ssl.create_default_context(cafile=str(root / "test.pem"))
swarm = secrets.token_hex(16)


def call(op, **fields):
    data = json.dumps(dict(swarm=swarm, op=op, actor="lead", **fields)).encode()
    req = urllib.request.Request(url + "/v1/swarm", data, {"X-Device-Key": owner["key"], "Content-Type": "application/json"})
    with urllib.request.urlopen(req, context=context, timeout=5) as response:
        return json.load(response)


class Chat(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        assert self.path == "/v1/chat/completions"
        assert not self.headers.get("X-Device-Key")
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert request["model"] == "script"
        messages = request["messages"]
        if messages[-1]["role"] == "tool":
            result = messages[-1]["content"]
            assert "<untrusted>" in result
            count = int(result.split("<untrusted>")[1].split("</untrusted>")[0].strip())
            message = dict(role="assistant", content=f"Total {count}")
            stop = "stop"
        else:
            assert [tool["function"]["name"] for tool in request["tools"]] == ["workspace"]
            args = json.dumps(dict(action="words", target="input.txt"))
            tool = dict(id="count", type="function", function=dict(name="workspace", arguments=args))
            message = dict(role="assistant", content=None, tool_calls=[tool])
            stop = "tool_calls"
        response = dict(choices=[dict(index=0, message=message, finish_reason=stop)],
                        usage=dict(prompt_tokens=21, completion_tokens=7, total_tokens=28))
        data = json.dumps(response).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def test_worker():
    call("create", title="worker contract", limits=dict(working=1, members=2, tokens=56))
    folder = root / "files"
    folder.mkdir()
    words = secrets.randbelow(900) + 10
    (folder / "input.txt").write_text("value " * words)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Chat)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(root / "test.pem", root / "key.pem")
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    trust = root / "trust.p12"
    subprocess.run(["keytool", "-importcert", "-noprompt", "-file", root / "test.pem",
                    "-keystore", trust, "-storepass", "changeit"], check=True)
    env = dict(PATH=os.environ["PATH"], SWARM_URL=url, SWARM_ID=swarm, SWARM_LABEL="test computer",
               SWARM_CREDENTIALS=str(root / "computer"), SWARM_FOLDER=str(folder),
               MODEL_NAMES="script", MODEL_URL=f"https://127.0.0.1:{server.server_port}/v1", MODEL_KEY="test",
               JAVA_OPTS=f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=changeit")
    worker = Path(__file__).parent / "build/install/worker/bin/worker"
    subprocess.run([worker, "pair"], env=dict(env, SWARM_INVITE=call("invite")["code"]), check=True)
    node = next(d["node"] for d in call("devices")["devices"] if d["kind"] == "computer")
    call("add", members=[dict(name="computer", node=node, role="worker", brief="Count words in input.txt")])
    process = subprocess.Popen([worker, "run"], env=env)
    try:
        until = time.monotonic() + 30
        while not (messages := call("read", count=10)["messages"]):
            assert process.poll() is None and time.monotonic() < until, "worker did not produce a result"
            time.sleep(.25)
        assert len(messages) == 1 and messages[0]["post"]["body"] == f"Total {words}", messages
        member = next(m for m in call("members")["members"] if m["spec"]["name"] == "computer")
        assert member["phase"] == "idle" and member["appliedModel"] == "script", member
        print("Installed worker completed randomized file task over HTTPS")
    finally:
        process.terminate()
        process.wait(timeout=10)
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    test_worker()
