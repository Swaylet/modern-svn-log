# Modern SVN Log

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![IntelliJ Platform](https://img.shields.io/badge/IntelliJ%20Platform-2024.3%2B-orange.svg)](https://plugins.jetbrains.com/)

A modern, Git-Log-style Subversion (SVN) history viewer for JetBrains IDEs (IntelliJ IDEA 2024.3+ and all IntelliJ-based IDEs).

> 专为 JetBrains 系列 IDE 打造的现代化类 Git Log 风格 Subversion (SVN) 历史浏览与对比插件，原生适配亮/暗主题与中英文界面。

## Features

- **Modern Single-Row Filter Bar**: Instant filtering by text, revision number, regular expression (`.*`), match case (`Cc`), branch/repository URL, multi-select authors, date presets/custom range, and module/sub-path.
- **Visual Timeline & Commit Badges**: Crisp timeline graph rail with distinct indicators and badges for regular commits, branch merges, and tags, plus live search-match highlighting.
- **Local Incremental Disk Cache**: Compressed `.json.gz` local cache for instant startup and millisecond-level client-side filtering; incremental refresh fetches only new revisions, with smooth infinite scroll / Load More for older history.
- **Multi-Module Nested Working Copy Discovery**: Automatically detects single-module roots, branch parent directories, and deeply nested multi-module `.svn` working copies.
- **Compact Changed-Files Tree & Native Diff**: Switch between compact folder tree (auto-collapsing single-child directories) and prefix-stripped flat list; double-click any file or press `Ctrl+D` to open JetBrains' native Diff viewer (with UTF-8 / GBK auto-detection).
- **Compare Any Two Revisions**: Select any two commits (`Ctrl+Click`) to compute exact net file differences (`svn diff --summarize`) and inspect every changed file in the native multi-file Diff viewer.
- **Precise Single-File / Subdirectory History**: Right-click any file or directory in the Project View, Editor, or Changed Files pane to fetch its complete server-side history.
- **Multi-Tab & Bilingual UI**: Open multiple independent log tabs (`+`), remember last opened working copy per project, and switch seamlessly between English and Simplified Chinese based on IDE language.

## Requirements

- JetBrains IDE **2024.3** or newer (IntelliJ IDEA, WebStorm, PyCharm, GoLand, Rider, PhpStorm, etc.)
- Command-line `svn` client installed (e.g., TortoiseSVN with **command line client tools** on Windows, `brew install subversion` on macOS, or `apt install subversion` on Linux)

## Building from Source

```bash
./gradlew buildPlugin
```

The installable plugin archive will be created in `build/distributions/modern-svn-log-<version>.zip`.

## License

[MIT](LICENSE) © 2026 [Swaylet](https://github.com/Swaylet)
