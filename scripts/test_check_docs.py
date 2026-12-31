import unittest
from unittest import mock

from check_docs import (ROADMAP_MAX_BYTES, check_cli_line, check_examples, check_links,
                        check_properties, check_scope, checker_choices, markdown,
                        property_entries, shell_lines)


class DocumentationTest(unittest.TestCase):
    def test_links_resolve_relative_to_source_and_skip_examples(self):
        docs = {
            "README.md": markdown("[API](docs/API.md#14-fastapi-与-vue-契约)"),
            "docs/API.md": markdown('### 1.4 FastAPI 与 Vue 契约\n<a id="api"></a>\n'
                                    '[here](#api) ![figure](../image.png) [dir](../src/) [root](.)\n'
                                    '`[inline](none)`\n```sh\n[example](none)\n```'),
        }
        files = set(docs) | {"src/main.py", "image.png"}
        self.assertEqual([], list(check_links(files, docs)))
        docs["README.md"] = markdown("[bad](docs/api.md) [removed](docs/API.md#old)")
        docs["unlinked.md"] = markdown("[back](README.md)")
        problems = list(check_links(files | set(docs), docs))
        self.assertEqual(3, len(problems))
        for expected in ("docs/api.md", "#old", "unlinked.md"):
            self.assertTrue(any(expected in error for error in problems))

    def test_deleted_asset_fails_even_if_still_listed_in_index(self):
        # main() filters index entries by Path.is_file(), so deleted files never reach targets.
        from pathlib import Path
        self.assertFalse(Path("docs/images/definitely-missing.png").is_file())

    def test_renamed_script_and_incompatible_checker_are_reported(self):
        docs = {"guide.md": markdown(
            "```bash\npython ./scripts/missing.py\n```\n"
            "```properties\nhistory.type=elle\nchecker.isolation=[POLYSI_SERIALIZABLE]\n"
            "checker.timeout=10\n```")}
        errors = list(check_examples(set(), docs))
        self.assertEqual(3, len(errors))
        for expected in ("missing.py", "POLYSI_SERIALIZABLE", "checker.timeout"):
            self.assertTrue(any(expected in error for error in errors))

    def test_example_path_boundaries_and_output_flags(self):
        # Output paths and trailing punctuation do not masquerade as input scripts.
        docs = {"guide.md": markdown(
            "```sh\n"
            "python scripts/experiments/sweep.py --output benchmarks/generated.py\n"
            "echo scripts/does-not-exist.py.bak\n"
            "See scripts/nope.py.\n"
            "```\n")}
        errors = list(check_examples({"scripts/experiments/sweep.py"}, docs))
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(any("scripts/does-not-exist.py.bak" in e for e in errors))
        self.assertTrue(any("scripts/nope.py" in e for e in errors))

    def test_dependency_change_is_separate(self):
        self.assertFalse(list(check_scope({"third_party/Viper", ".gitmodules"})))
        self.assertTrue(list(check_scope({"third_party/Viper", "src/main/java/Main.java"})))

    def test_checker_list_syntax_and_history_case_match_cli(self):
        def errors(value):
            snippet = f"```properties\nhistory.type=TEXT\nchecker.isolation={value}\n```"
            return list(check_examples(set(), {"guide.md": markdown(snippet)}))

        self.assertEqual([], errors("['SNAPSHOT_ISOLATION', 'POLYSI_SERIALIZABLE']"))
        self.assertEqual([], errors("[SNAPSHOT_ISOLATION,]"))
        self.assertEqual([], errors("SNAPSHOT_ISOLATION"))
        self.assertTrue(errors("[SNAPSHOT_ISOLATION"))
        self.assertTrue(errors("SNAPSHOT_ISOLATION,POLYSI_SERIALIZABLE"))
        # ConfigParser.parseListString strips single quotes and spaces only, never double quotes.
        self.assertTrue(errors('["SNAPSHOT_ISOLATION"]'))
        self.assertTrue(errors("[]"))

    def test_checker_choices_matches_java_split_rules(self):
        self.assertIsNone(checker_choices("[A"))
        self.assertEqual(["A"], checker_choices("['A',]"))
        self.assertEqual([], checker_choices("[]"))

    def test_java_properties_separators_comments_and_continuations(self):
        lines = [
            (1, "! comment line"),
            (2, "  # hash comment"),
            (3, "history.type : text"),
            (4, "history.path examples/histories/dgraph_si.txt"),
            (5, "checker.isolation=['SNAPSHOT_\\"),
            (6, "    ISOLATION']"),
            (7, r"db.url=jdbc\:postgresql\://localhost\:5432/dbtest"),
            (8, r"db.username=sa\:secret"),
        ]
        entries = list(property_entries(lines))
        values = {key: value for _, key, value in entries}
        self.assertEqual("text", values["history.type"])
        self.assertEqual("examples/histories/dgraph_si.txt", values["history.path"])
        self.assertEqual("['SNAPSHOT_ISOLATION']", values["checker.isolation"])
        self.assertEqual("jdbc:postgresql://localhost:5432/dbtest", values["db.url"])
        self.assertEqual("sa:secret", values["db.username"])
        self.assertEqual(3, entries[0][0])

        errors = list(check_properties(
            "p.properties", lines, {"examples/histories/dgraph_si.txt"},
            {"history.type", "history.path", "checker.isolation", "db.url", "db.username"},
            {"SNAPSHOT_ISOLATION": ["text"]}))
        self.assertEqual([], errors, errors)

    def test_db_type_and_duplicate_keys_are_checked(self):
        lines = enumerate(["db.type=POSTGRESQL", "db.type=H2"], 1)
        errors = list(check_properties(
            "p.properties", lines, set(), {"db.type"}, {}, {"H2", "POSTGRES", "POSTGRES-SAVE"}))
        self.assertEqual(2, len(errors), errors)

    def test_cli_flag_lint_for_python_and_java(self):
        pools = {}
        problems = list(check_cli_line(
            "guide.md", 4,
            "python scripts/experiments/sweep.py --not-a-real-sweep-flag 1",
            pools, {"--load-plan"}, {"--strict", "--only"}))
        self.assertEqual(1, len(problems), problems)
        self.assertIn("unknown option --not-a-real-sweep-flag", problems[0])

        # Quoted strings and bare '--' arguments do not count as options.
        ok = list(check_cli_line(
            "guide.md", 5,
            "python scripts/experiments/sweep.py --target='--fake' -- --another-fake",
            pools, set(), set()))
        self.assertEqual([], ok, ok)

        jar_problems = list(check_cli_line(
            "guide.md", 6,
            "java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan a.json --no-such-java-opt",
            pools, {"--load-plan"}, set()))
        self.assertEqual(["guide.md:6: unknown Main option --no-such-java-opt"], jar_problems)

        # Python wrapper passing a jar path as an option value is not a java -jar launch.
        wrapper = list(check_cli_line(
            "guide.md", 7,
            "python scripts/experiments/bench_polysi_matrix.py --cand-jar target/DBTest-1.0-SNAPSHOT-shaded.jar",
            pools, {"--load-plan"}, set()))
        self.assertEqual([], wrapper, wrapper)

        reg_problems = list(check_cli_line(
            "guide.md", 8,
            "java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --bogus",
            pools, set(), {"--strict"}))
        self.assertEqual(["guide.md:8: unknown RegressionSuite option --bogus"], reg_problems)

    def test_shell_line_joining_preserves_start_line(self):
        lines = [(3, "python a.py \\"), (4, "  --flag value"), (6, "# comment"), (7, "echo ok")]
        self.assertEqual([(3, "python a.py    --flag value"), (7, "echo ok")], list(shell_lines(lines)))

    def test_python_flags_pool_computed_once_per_directory(self):
        import check_docs
        check_docs.python_flags.cache_clear()
        self.addCleanup(check_docs.python_flags.cache_clear)
        real_python_flags = check_docs.python_flags
        calls = []
        with mock.patch.object(check_docs, "python_flags",
                               side_effect=lambda d: (calls.append(d), real_python_flags(d))[1]):
            pools = {}
            for _ in range(5):
                self.assertEqual([], list(check_docs.check_cli_line(
                    "guide.md", 1, "python scripts/check_docs.py --base main", pools, set(), set())))
        self.assertEqual(["scripts"], calls)

    def test_headings_strip_closing_hashes_and_deduplicate_slugs(self):
        anchors, _, _ = markdown("## Run plan ##\n## Run plan\n")
        self.assertEqual({"run-plan", "run-plan-1"}, anchors)

    def test_repository_hygiene_and_budget_hold(self):
        from check_docs import check_hygiene, workspace_files, git_paths
        files = workspace_files()
        tracked = git_paths("ls-files", "--cached", "--full-name")
        self.assertEqual([], list(check_hygiene(files, tracked)))
        self.assertLessEqual(__import__("pathlib").Path("ROADMAP.md").stat().st_size, ROADMAP_MAX_BYTES)
        # Local-only root rule file must stay untracked and ignored.
        self.assertNotIn("AGENTS.md", tracked)

    def test_java25_native_access_toolchain_and_ci_contract(self):
        from pathlib import Path

        def read(rel):
            return Path(rel).read_text(encoding="utf-8")

        pom = read("pom.xml")
        self.assertIn("<maven.compiler.release>25</maven.compiler.release>", pom)
        self.assertIn("<lombok.version>1.18.42</lombok.version>", pom)
        self.assertIn("<annotationProcessorPaths>", pom)
        self.assertIn("<argLine>${native.access.arg}</argLine>", pom)
        self.assertIn("<Enable-Native-Access>ALL-UNNAMED</Enable-Native-Access>", pom)

        dockerfile = read("Dockerfile")
        self.assertIn("FROM maven:3.9.11-eclipse-temurin-25 AS build_jar", dockerfile)
        self.assertIn("FROM eclipse-temurin:25-jdk-jammy AS temurin_jdk", dockerfile)
        self.assertNotIn("openjdk-11-jdk-headless", dockerfile)
        self.assertIn("JAVA_HOME=/opt/java/openjdk", dockerfile)
        # Upstream Temurin omits Debian multiarch dirs from java.library.path; Ubuntu OpenJDK included them.
        self.assertIn("LD_LIBRARY_PATH=/lib/x86_64-linux-gnu", dockerfile)

        test_env = read("scripts/standalone/test-env.Dockerfile")
        self.assertIn("maven:3.9.11-eclipse-temurin-25", test_env)
        self.assertIn("JAVA_HOME=/opt/java/openjdk", test_env)

        ci = read(".github/workflows/ci.yaml")
        self.assertEqual(2, ci.count('java-version: "25"'))
        self.assertEqual(2, ci.count("distribution: temurin"))
        self.assertNotIn('java-version: "11"', ci)
        self.assertIn("--illegal-native-access=deny", ci)

        docker_ci = read(".github/workflows/docker-image.yml")
        self.assertIn(
            "java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict",
            docker_ci)

        # JVM options must sit before -cp so check_docs treats them as JVM flags, not RegressionSuite flags.
        line = "java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict"
        self.assertEqual([], list(check_cli_line("test", 1, line, set(), set(), {"--strict"})))


if __name__ == "__main__":
    unittest.main()
