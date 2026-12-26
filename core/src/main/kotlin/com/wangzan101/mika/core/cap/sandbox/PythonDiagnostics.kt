package com.wangzan101.mika.core.cap.sandbox

import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.net.URI

/** One offline stdio language server per inspection. Source comes from an already gated file. */
object PythonDiagnostics {
    val argv = listOf("/usr/bin/python3", "-IS", "-c", """
import ast, json, sys
def send(data):
    data['jsonrpc'] = '2.0'
    buf = json.dumps(data).encode()
    sys.stdout.buffer.write(('Content-Length: %d\r\n\r\n' % len(buf)).encode() + buf)
    sys.stdout.buffer.flush()
stream = sys.stdin.buffer
while True:
    header = stream.readline()
    if not header: break
    size = int(header.split(b':')[1])
    assert stream.readline() == b'\r\n'
    msg = json.loads(stream.read(size))
    method = msg['method']
    if method == 'initialize':
        send({'id':msg['id'],'result':{'capabilities':{'textDocumentSync':1}}})
    elif method == 'textDocument/didOpen':
        doc = msg['params']['textDocument']
        items = []
        try:
            ast.parse(doc['text'], filename=doc['uri'])
        except SyntaxError as e:
            prefix = (e.text or '')[:max(0,(e.offset or 1)-1)]
            point = {'line':max(0,(e.lineno or 1)-1),'character':len(prefix.encode('utf-16-le'))//2}
            items.append({'range':{'start':point,'end':point},'message':e.msg,'severity':1,'source':'python'})
        send({'method':'textDocument/publishDiagnostics','params':{'uri':doc['uri'],'version':doc['version'],'diagnostics':items}})
    elif method == 'shutdown':
        send({'id':msg['id'],'result':None})
    elif method == 'exit': break
""".trimIndent())

    fun read(process: SandboxProcess, path: String, text: String): List<String> {
        val uri = URI("file", "", "/workspace/$path", null).toASCIIString()
        val input = DataInputStream(process.stdout.buffered())
        fun send(method: String, params: JsonObject? = null, id: Int? = null) {
            val bytes = buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", method)
                if (id != null) put("id", id)
                if (params != null) put("params", params)
            }.toString().encodeToByteArray()
            process.stdin.write("Content-Length: ${bytes.size}\r\n\r\n".encodeToByteArray())
            process.stdin.write(bytes)
            process.stdin.flush()
        }
        fun receive(): JsonObject {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                require(header.length < 512)
                header.append(input.readUnsignedByte().toChar())
            }
            val n = header.toString().removePrefix("Content-Length: ").trim().toInt()
            require(n in 1..65536)
            return Json.parseToJsonElement(ByteArray(n).also { input.readFully(it) }.decodeToString()).jsonObject
        }
        send("initialize", buildJsonObject {
            put("processId", JsonNull)
            put("rootUri", JsonNull)
            putJsonObject("capabilities") {}
        }, 1)
        check(receive()["id"] == JsonPrimitive(1))
        send("initialized", buildJsonObject {})
        send("textDocument/didOpen", buildJsonObject {
            putJsonObject("textDocument") {
                put("uri", uri)
                put("languageId", "python")
                put("version", 1)
                put("text", text)
            }
        })
        val message = receive()
        check(message["method"] == JsonPrimitive("textDocument/publishDiagnostics"))
        val params = message.getValue("params").jsonObject
        check(params["uri"] == JsonPrimitive(uri) && params["version"] == JsonPrimitive(1))
        send("shutdown", id = 2)
        check(receive()["id"] == JsonPrimitive(2))
        send("exit")
        return params.getValue("diagnostics").jsonArray.map { item ->
            val start = item.jsonObject.getValue("range").jsonObject.getValue("start").jsonObject
            "${start.getValue("line").jsonPrimitive.int + 1}:${start.getValue("character").jsonPrimitive.int + 1}  " +
                item.jsonObject.getValue("message").jsonPrimitive.content
        }
    }
}
