# Oronix Translations (`app/i18n/`)

Oronix uses a lightweight, zero-dependency i18n pipeline (`tools/I18nCompiler.java`) that compiles human-readable JSON files in this directory into DEFLATE-compressed, line-indexed string tables inside the APK (`assets/i18n/`). Each added language adds only ~20 KB to the APK.

## How to Contribute a New Language (Single-File PR)

1. Copy `en.json` to `<bcp47-tag>.json` (for example: `ja.json`, `ko.json`, `zh-TW.json`, `de.json`, `fr.json`, `es.json`, `ru.json`, `pt-BR.json`).
2. Update the `_meta` block at the top of your file:
   ```json
   "_meta": {
     "tag": "ja",
     "nativeName": "日本語",
     "englishName": "Japanese",
     "order": 30
   }
   ```
   - `tag` must match the filename stem (e.g., `ja` for `ja.json`, `zh-TW` for `zh-TW.json`).
   - Do **not** set `"complete": true` if your translation is partial; untranslated keys automatically fall back to English at runtime.
3. Translate the string values while keeping all `printf`-style format specifiers (`%s`, `%d`, `%,d`, `%.1f`, `%1$s`, etc.) intact. You may reorder arguments using positional indices (`%2$s`, `%1$d`).
4. Validate your translation locally (only JDK 11+ is required for `make i18n`, no Android SDK needed):
   ```bash
   make i18n
   # or full test suite:
   make test
   ```
   `I18nCompiler.java` checks JSON validity, unknown keys, duplicate keys, and format specifier compatibility against `en.json`.
5. No Java or Manifest edits are required — the app automatically discovers all compiled languages in **Settings → App Language**.
