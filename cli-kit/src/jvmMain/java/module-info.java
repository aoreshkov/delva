/**
 * cli-kit: parser, help, completions, tables, terminal I/O and a program runner for command-line tools. Its only
 * dependency is the Kotlin standard library, which its API names, so a program reading it reads the library too.
 */
module app.oreshkov.clikit {
    requires transitive kotlin.stdlib;

    exports app.oreshkov.clikit;
}
