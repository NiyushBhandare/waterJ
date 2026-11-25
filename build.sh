#!/usr/bin/env bash
# Compile and test. Needs only a JDK 21: no build tool, no downloads.
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out/main out/test
if command -v python3 >/dev/null; then python3 hygiene.py; fi     # no invisible characters in source
javac --release 21 -Xlint:all -Werror -d out/main $(find src/main/java -name '*.java')
cp -r src/main/resources/. out/main/
javac --release 21 -Xlint:all -Werror -cp out/main -d out/test $(find src/test/java -name '*.java')
cp -r src/test/resources/. out/test/
java -ea -cp out/main:out/test water.testkit.Runner \
  water.index.SuffixArrayTest water.index.SuffixIndexTest water.index.CorpusTest water.index.TrieTest water.index.RadixTrieTest \
  water.clean.SipHashTest water.clean.BloomFilterTest water.clean.ParagraphDedupTest water.clean.MinHashTest water.clean.SensitiveTest water.clean.HiddenTextTest water.clean.PseudonymizerTest water.clean.NumericConflictTest \
  water.compile.CoverageTest water.compile.FrontierTest water.compile.ModelProfileTest water.compile.QueryScopeTest water.compile.AnswerCheckTest water.compile.DiffTest water.compile.DossierTest water.compile.EnglishTest water.compile.RelevanceTest \
  water.ingest.TokenizerTest water.ingest.TokenEstimatorTest water.ingest.DocumentTest water.ingest.RemoteFetchTest water.convert.ConvertTest water.convert.PdfTest \
  water.seal.SignerTest water.seal.TicketTest water.SessionStoreTest water.BriefingStoreTest water.ConfigAndLoaderTest water.SessionLedgerTest water.WorkspaceTest water.vault.VaultTest water.api.JsonTest water.api.ServerTest \
  water.lint.RulesLinterTest water.agent.AgentHookAndSetupTest water.mcp.McpServerTest water.cli.CliTest water.Phase6Test
