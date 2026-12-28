# streambox-tv

Android TV (IPTV) streaming приложение с поддержкой прямого эфира HLS/M3U8, категорий, поиска, избранного и онлайн-перевода через Gemini.

## Агент перевода Gemini (онлайн)

Приложение содержит встроенный агент перевода на базе Google Gemini API, который переводит
название текущего канала и описание передачи (EPG) в реальном времени.

- Файл агента: `app/src/main/java/com/streambox/tvonline/GeminiTranslator.kt` (`class GeminiTranslator`, `data class GeminiConfig`).
- Перевод выполняется напрямую через REST endpoint
  `https://generativelanguage.googleapis.com/v1beta/models/<model>:generateContent`
  (используется только встроенный `org.json`, без дополнительных зависимостей).
- Результаты кэшируются (LRU), чтобы переключение каналов не делало лишних запросов.

### Как включить

1. Откройте диалог «🌐 Перевод» (кнопка в панели управления).
2. Введите свой Gemini API-ключ (https://aistudio.google.com/app/apikey).
3. Выберите язык перевода (English, Russian, Spanish, German, French, Chinese, Turkish, Arabic).
4. Включите переключатель «Переводить онлайн».

Под каналом появится переведённое название и описание передачи. При смене канала перевод
обновляется автоматически.

> Для сетевых запросов в манифесте приложения должно быть разрешение `android.permission.INTERNET`.

## Сборка

```bash
# Linux/macOS
./build_apk_linux_mac.sh
# Windows
build_apk_windows.bat
```

Или через GitHub Actions (workflow `build-apk.yml`) — собирает `app-debug.apk`.
