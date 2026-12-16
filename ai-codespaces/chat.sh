#!/usr/bin/env bash
set -euo pipefail

if ! command -v ollama >/dev/null 2>&1; then
  echo 'Ollama не найдена. Установите её по инструкции: https://ollama.com/download/linux' >&2
  exit 1
fi

if ! ollama list >/dev/null 2>&1; then
  echo 'Не удалось подключиться к Ollama. Запустите ollama serve в другом терминале.' >&2
  exit 1
fi

model="${OLLAMA_MODEL:-dolphin-llama3:8b}"
echo "Запуск модели: $model (выход: /bye)"
exec ollama run "$model"
