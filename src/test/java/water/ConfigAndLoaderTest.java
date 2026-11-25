package water;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import water.testkit.Test;

class ConfigAndLoaderTest {

    @Test void configRoundTripsAtomically() throws Exception {
        Path dir = Files.createTempDirectory("waterj-cfg-test");
        Path file = dir.resolve("config.json");
        equal(true, Config.load(file).enabled(), "default enabled when missing");

        Config c = Config.defaults()
                .withLibraries(List.of(dir.toString()))
                .withEnabled(false)
                .withDefaultBudget(1800)
                .withDefaultModel("gpt")
                .withDefaultBriefing("exam")
                .withMinScore(0.5);
        c.save(file);

        Config loaded = Config.load(file);
        equal(c.libraries(), loaded.libraries(), "libraries");
        equal(false, loaded.enabled(), "enabled");
        equal(1800L, loaded.defaultBudget(), "budget");
        equal("gpt", loaded.defaultModel(), "model");
        equal("exam", loaded.defaultBriefing(), "briefing");
        equal(0.5, loaded.minScore(), "minScore");
    }

    @Test void ignoreRulesAndLibraryLoaderSkipJunkAndHonorGitignore() throws Exception {
        Path root = Files.createTempDirectory("waterj-loader-test");
        Files.writeString(root.resolve(".gitignore"), "*.log\nsecret-dir/\n");
        Files.writeString(root.resolve(".waterjignore"), "drafts/*.md\n");
        Files.writeString(root.resolve("notes.md"), "Glaciers carve wide alpine valleys.\n");
        Files.writeString(root.resolve("debug.log"), "noisy log ignored\n");
        Files.writeString(root.resolve("package-lock.json"), "{\"lockfileVersion\":3}\n");

        Files.createDirectories(root.resolve("node_modules/pkg"));
        Files.writeString(root.resolve("node_modules/pkg/index.js"), "console.log('ignored');\n");
        Files.createDirectories(root.resolve("secret-dir"));
        Files.writeString(root.resolve("secret-dir/a.txt"), "ignored by gitignore\n");
        Files.createDirectories(root.resolve("drafts"));
        Files.writeString(root.resolve("drafts/wip.md"), "ignored by waterjignore\n");
        Files.createDirectories(root.resolve("docs"));
        Files.writeString(root.resolve("docs/api.md"), "API rate limit is 500 requests per minute.\n");

        Workspace w = new Workspace();
        LibraryLoader.LoadSummary summary = LibraryLoader.load(w, List.of(root));
        equal(2, summary.loaded(), "only notes.md and docs/api.md loaded: " + w.state().docs());
        equal("docs/api.md", w.state().docs().get(0).name(), "sorted deterministically first");
        equal("notes.md", w.state().docs().get(1).name(), "sorted deterministically second");
        isTrue(summary.skipped() >= 4, "junk and ignored files skipped");
    }
}
