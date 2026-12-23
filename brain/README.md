# Glide Brain

Zero-dependency Python 3.10+ companion server for **Glide**.

## Commands

```bash
# Offline zero-key Dry Run demo
python3 -m glide_brain demo "Tap Network & internet"

# WebSocket + HTTP server (default: ws://127.0.0.1:8765/ws)
python3 -m glide_brain serve --model demo

# Single ADB step (requires adb on PATH)
python3 -m glide_brain adb "Open Settings"
python3 -m glide_brain adb "Scroll down" --execute

# MCP stdio server
python3 -m glide_brain mcp
```

## Supported `--model` Specs

- `demo` — offline heuristic planner
- `gemini:gemini-2.5-flash` (`GEMINI_API_KEY`)
- `openai:gpt-4.1-mini` (`OPENAI_API_KEY`)
- `anthropic:claude-sonnet-4-20250514` (`ANTHROPIC_API_KEY`)
- `openrouter:google/gemini-2.5-flash` (`OPENROUTER_API_KEY`)
- `deepseek:deepseek-chat` (`DEEPSEEK_API_KEY`)
- `ollama:qwen2.5:7b` (`http://127.0.0.1:11434/v1`)
- `lmstudio:local-model` (`http://127.0.0.1:1234/v1`)
- `vllm:default` (`http://127.0.0.1:8000/v1`)
