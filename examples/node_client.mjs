// AndroidAi gateway client for Node 18+ (built-in fetch, no dependencies).
// Usage:
//   ANDROIDAI_API_KEY=sk-androidai-... node node_client.mjs "Hello"
//   node node_client.mjs --server http://192.168.1.50:8080 "Hello"

const args = process.argv.slice(2);
let server = process.env.ANDROIDAI_SERVER || "http://127.0.0.1:8080";
const words = [];
for (let i = 0; i < args.length; i++) {
  if (args[i] === "--server" && args[i + 1]) {
    server = args[++i];
  } else {
    words.push(args[i]);
  }
}
const prompt = words.join(" ").trim() || "Say hello in one short sentence.";
const apiKey = process.env.ANDROIDAI_API_KEY || "";

const response = await fetch(server.replace(/\/$/, "") + "/v1/chat/completions", {
  method: "POST",
  headers: {
    "Content-Type": "application/json",
    ...(apiKey ? { Authorization: `Bearer ${apiKey}` } : {}),
  },
  body: JSON.stringify({
    model: "androidai-local",
    messages: [{ role: "user", content: prompt }],
    stream: true,
    temperature: 0.7,
    max_tokens: 512,
  }),
});

if (!response.ok) {
  console.error(`HTTP ${response.status}: ${await response.text()}`);
  process.exit(1);
}

const reader = response.body.getReader();
const decoder = new TextDecoder();
let buffer = "";
for (;;) {
  const { done, value } = await reader.read();
  if (done) break;
  buffer += decoder.decode(value, { stream: true });
  const parts = buffer.split("\n\n");
  buffer = parts.pop();
  for (const part of parts) {
    for (const line of part.split("\n")) {
      if (!line.startsWith("data:")) continue;
      const payload = line.slice(5).trim();
      if (payload === "[DONE]") continue;
      const chunk = JSON.parse(payload);
      const piece = chunk.choices?.[0]?.delta?.content;
      if (piece) process.stdout.write(piece);
    }
  }
}
process.stdout.write("\n");
