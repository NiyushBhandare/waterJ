class Waterj < Formula
  desc "Local, deterministic AI context compiler and citation verifier"
  homepage "https://github.com/OWNER/waterj"
  url "https://github.com/OWNER/waterj/archive/refs/tags/v2.0.0.tar.gz"
  sha256 "REPLACE_WITH_RELEASE_TARBALL_SHA256"
  license :cannot_represent # FSL-1.1-MIT (source-available, converts to MIT after 2 years)

  depends_on "openjdk@21"

  def install
    java_home = Formula["openjdk@21"].opt_prefix
    ENV["JAVA_HOME"] = java_home
    mkdir "build_classes"
    sources = Dir["src/main/java/**/*.java"]
    system "#{java_home}/bin/javac", "--release", "21", "-d", "build_classes", *sources
    cp_r Dir["src/main/resources/*"], "build_classes/"
    system "#{java_home}/bin/jar", "--create", "--file", "waterj.jar",
           "--main-class", "water.cli.Cli", "-C", "build_classes", "."
    libexec.install "waterj.jar"
    (bin/"water").write <<~SH
      #!/bin/bash
      exec "#{java_home}/bin/java" -jar "#{libexec}/waterj.jar" "$@"
    SH
  end

  test do
    assert_match "water", shell_output("#{bin}/water --help")
  end
end
