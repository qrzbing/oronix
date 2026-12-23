# Oronix Translations (`app/i18n/`)

Oronix uses a lightweight, zero-dependency i18n pipeline (`tools/I18nCompiler.java`) that compiles modular JSON files in `<bcp47-tag>/` subdirectories into DEFLATE-compressed, line-indexed string tables inside the APK (`assets/i18n/`). Each added language adds only ~20 KB to the APK.

## Directory Layout

Each language lives in its own directory named after its BCP-47 tag (for example: `en/`, `zh-CN/`, `ja/`, `ko/`, `de/`, `pt-BR/`):

```text
app/i18n/
├── en/
│   ├── _meta.json         # Language metadata (tag, nativeName, englishName, order, complete)
│   ├── audio.json         # audio.*
│   ├── common.json        # common.*, app.*, uikit.*, log.*, ssh.*
│   ├── instance.json      # inst.*, desktop.*, distro.*, cfg.*, svc.*, term.*, portal.*
│   ├── main.json          # main.*, create.*, launch.*
│   ├── nix_store.json     # store.*, repo.*, source.*, mirror.*, nix.*
│   ├── reliability.json   # rel.*
│   ├── settings.json      # setsec.*, settings.*
│   ├── templates.json     # tpl.*, tapply.*, tplstore.*
│   ├── turnip.json        # turnip.*, gpu.*
│   └── wayland.json       # wl.*, wayland.*, ext.*, tasks.*, dnd.*
└── zh-CN/
    └── ...
```

- Keys keep their full dot-prefixed names (`"module.key": "value"`) so global searches and `S.<module_key>` stay 1:1.
- Legacy top-level single-file translations (`app/i18n/<tag>.json`) are **not** supported.

## How to Contribute a New Language

1. Copy the `app/i18n/en/` directory to `app/i18n/<bcp47-tag>/` (for example: `ja/`, `ko/`, `zh-TW/`, `de/`, `fr/`, `es/`, `ru/`, `pt-BR/`).
2. Update `<bcp47-tag>/_meta.json`:
   ```json
   {
     "tag": "ja",
     "nativeName": "日本語",
     "englishName": "Japanese",
     "order": 30
   }
   ```
   - `tag` must match the directory name (e.g., `ja` for `ja/`, `zh-TW` for `zh-TW/`).
   - Do **not** set `"complete": true` if your translation is partial; untranslated keys automatically fall back to English at runtime.
3. Translate the string values in each `<module>.json` while keeping all `printf`-style format specifiers (`%s`, `%d`, `%,d`, `%.1f`, `%1$s`, etc.) intact. You may reorder arguments using positional indices (`%2$s`, `%1$d`).
4. Validate your translation locally (only JDK 11+ is required for `make i18n`, no Android SDK needed):
   ```bash
   make i18n
   # or full test suite:
   make test
   ```
   `I18nCompiler.java` checks JSON validity, cross-file duplicate keys, unknown keys, and format specifier compatibility against `en/`.
5. No Java or Manifest edits are required — the app automatically discovers all compiled languages in **Settings → App Language**.
