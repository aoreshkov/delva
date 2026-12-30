# Changelog

All notable changes to `cli-kit` and `cli-kit-testing` are documented in this file. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the kit adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html), with versions of its own, independent of Delva's; see
[Versioning](README.md#versioning). Version 0.1.0 came out with Delva, under the group `app.oreshkov.delva`, and is
listed in [Delva's changelog](../CHANGELOG.md#010---2026-10-15).

## [Unreleased]

### Added

- Both jars are named JPMS modules, `app.oreshkov.clikit` and `app.oreshkov.clikit.testing`, rather than automatic
  ones, so a modular program can require them and `jlink` can link it, the kit included, into a runtime image.
- `TerminalIo.errInteractive` and `TerminalIo.errStyler`, and `Tty.errInteractive`: whether stderr is a terminal as
  well as stdout, and the colours of what goes there. `SystemTerminalIo` takes both as parameters, which changes its
  JVM constructor.

### Changed

- At a terminal, output fits the terminal's width when neither `--width` nor `COLUMNS` sets one, rather than 80
  columns. Asking it is a native call on Linux and macOS too, so a program that grants no native access gets the JDK's
  warning there as well.
- `CommandFailure` takes a status of 1 to 255: a shell reads 256 as success.
- `ParseResult.Help` is no longer a data class, and only the parser makes one.
- Once stdout failed, writing more to the payload stream throws an `IOException`, so a command whose reader left, or
  whose disk is full, stops rather than produce the rest. `Program.run` answers with exit status 74, as before.
- With stderr redirected and stdout at a terminal, as under `2> log`, progress lines aren't drawn and stderr gets no
  colour, which before followed stdout.
- Two `InputSource.File` with the same path are equal, and so are `InlineOrFile.FromInput` of them.

### Removed

- `Progress.clearShown()` is internal: the terminal's shutdown hook is what calls it. So is `Progress.Companion`, which
  has nothing public left.

### Fixed

- An interrupted program ends even when nobody reads its stdout, which the shutdown hook waited for without a limit, and
  what a command left in stdout's buffer is delivered even when nothing is written after it.
- An `Error` thrown by one `onInterrupt` action no longer keeps the others from running, and registering an action while
  the JVM shuts down no longer throws.
- On Windows, a stream still on a console is written in that console's charset when the other one is redirected.
- A user or system configuration file whose path goes through something that isn't a directory counts as missing, like
  any other that doesn't exist, rather than stopping the program.
- A duration of thousands of characters is refused rather than ending in a `StackOverflowError`.
- A cluster of short options that ends in one taking a value, such as `-vd /data`, takes the next word as that value
  before a subcommand too, where the word was read as a subcommand.
- A fish completion script keeps a help summary or choice with a backslash in it, which left its quote open.

### Security

- `confirm` and `readSecret` escape control characters in what they ask, as every other message does.
- The bash completion script no longer expands a choice that holds `$(…)`, a backquote or `${…}`.

## [0.5.0] - 2026-11-20

### Added

- `GoldenFiles.assertSurface(program)` pins what a program prints by running it, so the files show its configuration
  and its argument files, which a command tree can't say; `Program.root` is the tree it runs.

### Changed

- `Constraint.RequiresValue` is no longer experimental and needs no opt-in.
- Argument files (experimental): only the first argument can name one. Every later word is taken as typed, so an
  operand such as `@id` needs no `@@` and never reads a file, and `tool query @args.txt` no longer expands.

### Fixed

- `completion <shell>` prints its script whatever the commands above it ask for: a required option, an invalid value in
  a variable or a broken constraint no longer stops it, so it works where nothing has been configured.

## [0.4.0] - 2026-11-05

### Added

- A warning when the command line gives a single-value option different values, such as `--limit 1 … --limit 100`:
  the last one is still used, and the warning names the option and how many times it was given, never the values.
- Argument files, opt-in and experimental: with `Program.withArgumentFiles()`, `@args.txt` where an option or operand
  is read stands for the file's lines, one argument each, so an argument holding `|`, `&` or `^` gets past a Windows
  `.bat` start script; an option's value is never read as a file, and `@@` starts a literal `@`.
- An option given positionally, experimental: `Argument.Single.spelling(option)` declares `[forms-dir]` as another
  spelling of `--forms-dir`, one value that either handle reads, so the option's variable and configuration key fill
  in only when neither spelling is on the command line; both spellings at once is a usage error.

### Changed

- With stdout and stderr merged on one reader, as under `2>&1`, notices, warnings and errors keep their place among the
  payload's lines instead of arriving before it: every write to stderr first delivers what stdout holds.
- A line break in a notice, a warning, an error or a log line starts a continuation line, indented under the message
  and marked `│` (or `|`), instead of showing as `\u000A`. Each such entry is one write to stderr, so entries from
  several threads don't interleave, and `TerminalIo.errLine` now writes its text and line break in one `err` call.
- A missing required option's error names the other ways to give it, its positional spelling, its variable and its
  configuration key: `missing required option --forms-dir (or <forms-dir>, or FORMS_DIR)`.
- Positional arguments are read before any option's variable or setting, so an extra argument is reported before an
  invalid variable.

### Security

- A stack trace printed under `--verbose` keeps each exception's message on one line, so a line break in a message
  can no longer start a line that passes for a log entry.

## [0.3.0] - 2026-10-21

### Added

- Help's Environment section lists the variables the kit reads for `--no-color` and `--width`: `NO_COLOR`,
  `FORCE_COLOR`, `CLICOLOR_FORCE` and `COLUMNS`. A command can't declare them itself.
- `StandardOptions.help`, a `help [command]...` command that shows a command's help page.
- Command aliases (`CommandSpec(aliases = …)`), and former names and deprecation for options and commands
  (`formerNames`, `deprecated`), still parsed and warned about on use.
- Values for options from configuration files: `Option.Single(config = …)` names an option's key, and
  `ConfigurationFiles` reads it from the project, user and system files where XDG and Windows put them. Help tags the
  option `[config: …]` and lists the keys in a Configuration section. `Settings`, `ConfigurationFiles` and the
  constructors that take them are experimental.

### Changed

- A command that declares two subcommands with the same name, or that can be typed the same way through an alias or
  a former name, is refused when it's built.
- `ParseResult` has a new subtype, `ConfigurationError`, for a configuration file that can't be read or gives a value
  that isn't valid (exit status 78), so an exhaustive `when` over it needs a branch.

## [0.2.0] - 2026-10-18

### Added

- `HelpRenderer(styler, programName, width)`, a renderer that wraps to a given width.
- `ConversionResult.Unset` and `unsetWhen`, for values that mean "not given", such as an unfilled template. The parser
  treats them as absent and `Program` prints the converter's notice as a warning.
- An Environment section in help, listing each option's variable and those a command declares with
  `CommandSpec(environment = …)` and `EnvironmentVariable`.
- Experimental API, which needs `@OptIn(ExperimentalCliKitApi::class)` and may change in a minor release:
  `Constraint.RequiresValue`, for "this option needs that one to have one of these values".

### Changed

- `cli-kit` and `cli-kit-testing` are published under the Maven group `app.oreshkov.clikit`, matching their package
  and module names, and are released on their own, with versions of their own. 0.1.0 was their last release under
  `app.oreshkov.delva`, so change the group when updating.
- Help pages wrap to the terminal width, at most 100 columns. A `help` text can hold paragraphs and line breaks;
  command lists and completion scripts show its first line.
- `ConversionResult` has a new subtype, `Unset`, so an exhaustive `when` over it needs a branch for it. Recompile code
  that inlined `ConversionResult.map`.
- `Constraint` has a new subtype, `RequiresValue`, so an exhaustive `when` over it needs a branch for it.

### Fixed

- A run that wrote nothing to stdout no longer exits 74 when another writer on the same stream failed.

[Unreleased]: https://github.com/aoreshkov/delva/compare/cli-kit-v0.5.0...HEAD
[0.5.0]: https://github.com/aoreshkov/delva/releases/tag/cli-kit-v0.5.0
[0.4.0]: https://github.com/aoreshkov/delva/releases/tag/cli-kit-v0.4.0
[0.3.0]: https://github.com/aoreshkov/delva/releases/tag/cli-kit-v0.3.0
[0.2.0]: https://github.com/aoreshkov/delva/releases/tag/cli-kit-v0.2.0
