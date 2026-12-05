# Changelog

## 1.1.0 (unreleased)

### Added (2026-12-05: run settings file)

- `RunSettingsStore.writeFile(file, script, settings)` and `readFile(file)`: one script's run settings (arguments, redirects,
  working directory) in a file in the store's own format, so Fsh Studio can save it and `fshdb --settings` on another computer can
  read it. A Studio store with the settings of one script is a run settings file too; one with several is refused. The store and the
  file share one line reader and writer (`parse`, `format`); the store's file is unchanged.

### Changed (2026-12-01: inherits parley-parent)

- The pom inherits parley-parent (the groupId stays `us.bringardner`), so the license, developer, scm and the
  `snapshots` and `release` profiles come from the parent, and the jar records its commit, project version and build
  time in `META-INF/parley/build-info/parley-fsh-debug.properties`.
- The jar's `Automatic-Module-Name` is `us.bringardner.parley.fsh.debug` (it was `us.bringardner.fsh.debug`), the name the parent requires.

First version: running and debugging fsh scripts, with no user interface, shared by Fsh Studio
and fshdb.

- The variable a login shell sees while its environment is read is `FSH_STUDIO_ENVIRONMENT_READER`
  (it was `FSH_IDE_ENVIRONMENT_READER` in Fsh Studio).

- `ScriptText`, `ScriptDocument`, `ScriptRun`, `RunSettings`, `RunSettingsStore`, `DebugSession`,
  `DebugVariables`, `Breakpoint`, `Watchpoint`, `Variable`, `ShellEnvironment`, `Completions` and
  `Template` moved here from Fsh Studio's `us.bringardner.fsh.ide.core` package, as they were, to
  `us.bringardner.fsh.debug`, with their tests. fshdb used to depend on Fsh Studio's jar for them.
- `SettingsFolder` is the settings folder in the user's home, `~/.fsh-studio` (it was
  `~/.fsh-ide`); the run settings are kept there, and Fsh Studio keeps its configuration and
  spelling words there too. Settings in `~/.fsh-ide` are not copied across.
- `ShellEnvironment.setForTests` is public, so Fsh Studio's tests can still use it.
