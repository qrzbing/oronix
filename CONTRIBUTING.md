# Contributing to Oronix / 贡献指南

[English](#english) | [简体中文](#简体中文)

---

## English

Thank you for your interest in contributing to **Oronix**! Bug reports, pull requests, and translations under [app/i18n/](app/i18n/) are all welcome.

### License & Dual-Licensing Grant

Oronix is dual-licensed under the **GNU General Public License v3.0 (`GPL-3.0-only`)** and a **Commercial License**.

To keep dual licensing legally clear without restricting open-source collaboration, by submitting a pull request, patch, translation, or other contribution to this repository, you agree that:

1. **Originality / Authority**: Your contribution is your original work (or you have the legal authority and right to submit it under these terms).
2. **Open-Source License**: Your contribution is licensed under **`GPL-3.0-only`** as part of Oronix.
3. **Commercial Relicensing Right**: While you retain copyright ownership of your contribution, you grant the Oronix project copyright holder (`qrzbing`) a perpetual, worldwide, non-exclusive, royalty-free, irrevocable license to use, modify, distribute, and relicense your contribution under alternative licenses (including commercial licenses).

If you do not agree with these terms, please do not submit pull requests to this repository (you remain completely free to fork and publish your changes independently under `GPL-3.0-only`).

### Before Opening a PR

- Run `make test` to verify C (`janux`, `wlbridge`, `wlgpu_sc`, `wlgpu_vk_mode`, `zinkkopper`, `vgbm`, `pabridge`, `ptybridge`, `gpbridge`), the static architecture gate (`tools/check-arch.sh`), and all pure-JVM Java test suites pass.
- See [AGENTS.md](AGENTS.md) for the repository architecture overview, package boundaries, engineering invariants, and the routing table to on-demand domain maps under `.agents/maps/`.
- For translation updates, run `make i18n` and verify `I18nTest` passes (see [app/i18n/README.md](app/i18n/README.md)).

---

## 简体中文

感谢你关注并参与 **Oronix**！欢迎提交 Issue、代码 Pull Request 以及 [app/i18n/](app/i18n/) 下的多语言翻译。

### 贡献授权与双协议声明

Oronix 采用 **`GPL-3.0-only` 与商业双授权**。

为了在保持开源协作的同时确保双授权的法律清晰性，向本仓库提交 Pull Request、补丁、翻译或其他贡献即表示你确认并同意：

1. **原创性与授权资格**：所提交的贡献为你本人原创作品，或你已依法取得按本条款提交该贡献的完整授权。
2. **开源许可**：你的贡献将作为 Oronix 的一部分以 **`GPL-3.0-only`** 协议发布。
3. **商业再许可权**：你仍保留自己贡献代码的著作权，但同时授予 Oronix 项目版权人（`qrzbing`）一项永久的、全球范围的、非排他的、免费的、不可撤销的许可，允许项目方在其他协议（包括商业授权协议）下使用、修改、分发和再许可你的贡献。

如果你不同意上述条款，请不要向本仓库提交 Pull Request（你仍然可以完全自由地遵循 `GPL-3.0-only` Fork 并独立发布你的修改）。

### 提交 PR 前请自检

- 运行 `make test`，确认 C（`janux`、`wlbridge`、`wlgpu_sc`、`wlgpu_vk_mode`、`zinkkopper`、`vgbm`、`pabridge`、`ptybridge`、`gpbridge`）、静态架构边界门禁（`tools/check-arch.sh`）及全部纯 JVM Java 单测通过；
- 跨层架构总览、子包边界、工程不变量及 `.agents/maps/` 按需模块地图路由见 [AGENTS.md](AGENTS.md)；
- 如修改或新增多语言翻译，请运行 `make i18n` 并确认 `I18nTest` 通过（详见 [app/i18n/README.md](app/i18n/README.md)）。
