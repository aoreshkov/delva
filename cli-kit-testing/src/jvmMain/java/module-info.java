/**
 * cli-kit-testing: test doubles, a run harness and golden files for programs built on cli-kit, whose API it names.
 */
module app.oreshkov.clikit.testing {
    requires transitive app.oreshkov.clikit;
    requires kotlin.test;

    exports app.oreshkov.clikit.testing;
}
