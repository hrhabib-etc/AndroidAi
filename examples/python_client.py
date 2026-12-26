#!/usr/bin/env python3
"""Talk to the AndroidAi gateway from a PC, using only the Python stdlib.

Examples:
  python3 python_client.py "Explain photosynthesis in one sentence"
  python3 python_client.py --server http://192.168.1.50:8080 --api-key sk-androidai-... "Hello"
  python3 python_client.py --stream "Write a haiku about rain"
"""
import argparse
import json
import os
import sys
import urllib.request


def main() -> int:
    parser = argparse.ArgumentParser(description="AndroidAi gateway client (stdlib only)")
    parser.add_argument("prompt", nargs="*", help="your message")
    parser.add_argument("--server", default=os.environ.get("ANDROIDAI_SERVER", "http://127.0.0.1:8080"),
                        help="gateway base URL, e.g. http://192.168.1.50:8080")
    parser.add_argument("--api-key", default=os.environ.get("ANDROIDAI_API_KEY", ""),
                        help="API key set in the app (or ANDROIDAI_API_KEY env)")
    parser.add_argument("--model", default="androidai-local", help="model id (see GET /v1/models)")
    parser.add_argument("--stream", action="store_true", help="stream tokens as they generate")
    parser.add_argument("--system", default="You are a helpful assistant.")
    args = parser.parse_args()

    prompt = " ".join(args.prompt).strip() or "Say hello in one short sentence."
    url = args.server.rstrip("/") + "/v1/chat/completions"
    body = {
        "model": args.model,
        "messages": [
            {"role": "system", "content": args.system},
            {"role": "user", "content": prompt},
        ],
        "temperature": 0.7,
        "max_tokens": 512,
        "stream": args.stream,
    }
    request = urllib.request.Request(
        url,
        data=json.dumps(body).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            **({"Authorization": f"Bearer {args.api_key}"} if args.api_key else {}),
        },
        method="POST",
    )

    try:
        with urllib.request.urlopen(request, timeout=600) as response:
            if args.stream:
                for raw_line in response:
                    line = raw_line.decode("utf-8", "replace").strip()
                    if not line.startswith("data:"):
                        continue
                    payload = line[len("data:"):].strip()
                    if payload == "[DONE]":
                        break
                    chunk = json.loads(payload)
                    delta = chunk.get("choices", [{}])[0].get("delta", {})
                    piece = delta.get("content")
                    if piece:
                        sys.stdout.write(piece)
                        sys.stdout.flush()
                print()
            else:
                data = json.load(response)
                print(data["choices"][0]["message"]["content"])
    except Exception as exc:  # urllib URLError / HTTPError with a useful body
        body_text = ""
        if hasattr(exc, "read"):
            try:
                body_text = exc.read().decode("utf-8", "replace")
            except Exception:
                pass
        print(f"Request failed: {exc}\n{body_text}", file=sys.stderr)
        print("Check: phone + this PC on same Wi-Fi, gateway started in the app, "
              "model loaded, API key matches.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
