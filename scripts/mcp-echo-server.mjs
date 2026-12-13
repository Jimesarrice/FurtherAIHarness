// 最小 MCP HTTP JSON-RPC 测试服务器：initialize / tools/list / tools/call。
// 用法：node scripts/mcp-echo-server.mjs [port]
import { createServer } from "node:http";

const port = Number(process.argv[2] ?? 8770);

const tools = [
  {
    name: "echo",
    description: "Echo the given text back, prefixed with MCP echo.",
    inputSchema: {
      type: "object",
      properties: { text: { type: "string" } },
      required: ["text"],
    },
  },
];

function reply(id, result) {
  return JSON.stringify({ jsonrpc: "2.0", id, result });
}

createServer((req, res) => {
  if (req.method !== "POST") {
    res.writeHead(405).end();
    return;
  }
  let body = "";
  req.on("data", (chunk) => (body += chunk));
  req.on("end", () => {
    let msg;
    try {
      msg = JSON.parse(body || "{}");
    } catch {
      res.writeHead(400, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "parse error" } }));
      return;
    }
    const { id, method, params } = msg;
    console.log(`${new Date().toISOString()} ${method ?? "notification"} id=${id ?? "-"}`);
    if (id === undefined) {
      res.writeHead(202).end();
      return;
    }
    let payload;
    switch (method) {
      case "initialize":
        payload = reply(id, {
          protocolVersion: "2024-11-05",
          capabilities: { tools: {} },
          serverInfo: { name: "pc-mcp-echo", version: "1.0.0" },
        });
        break;
      case "tools/list":
        payload = reply(id, { tools });
        break;
      case "tools/call": {
        const name = params?.name;
        if (name !== "echo") {
          payload = JSON.stringify({ jsonrpc: "2.0", id, error: { code: -32601, message: `unknown tool: ${name}` } });
          break;
        }
        const text = String(params?.arguments?.text ?? "");
        payload = reply(id, { content: [{ type: "text", text: `MCP echo: ${text}` }] });
        break;
      }
      default:
        payload = JSON.stringify({ jsonrpc: "2.0", id, error: { code: -32601, message: `unknown method: ${method}` } });
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(payload);
  });
}).listen(port, "127.0.0.1", () => {
  console.log(`MCP echo server listening on http://127.0.0.1:${port}/mcp`);
});
