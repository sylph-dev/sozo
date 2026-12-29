#!/usr/bin/env python3
"""Scaffold a clean-room, external Sozo game plugin workspace.

Generates a standalone Gradle + Python workspace implementing:
  - sozo.plugin.api.SozoGamePlugin (registered via META-INF/services)
  - sozo.sozostudio.plugin.SozoStudioPlugin (registered via META-INF/services)
  - kataribe.plugins.KataribeGamePlugin (discovered via --plugin-dir)

All generated files use strictly generic placeholders and contain no local
absolute paths by default. Pass -PsozoRoot=/path/to/sozo or set SOZO_ROOT
when building against a local Sozo checkout.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path

_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import lift_status  # noqa: E402
import parity_diff  # noqa: E402

SLUG_RE = re.compile(r"^[a-z][a-z0-9_]{1,47}$")
PKG_SEG_RE = re.compile(r"^[a-z_][a-z0-9_]*$")
JAVA_KEYWORDS = frozenset(
    {
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
        "class", "const", "continue", "default", "do", "double", "else", "enum",
        "extends", "final", "finally", "float", "for", "goto", "if", "implements",
        "import", "instanceof", "int", "interface", "long", "native", "new",
        "package", "private", "protected", "public", "return", "short", "static",
        "strictfp", "super", "switch", "synchronized", "this", "throw", "throws",
        "transient", "try", "void", "volatile", "while", "true", "false", "null",
    }
)
SOZO_VERSION = "0.2.0-SNAPSHOT"


def to_pascal(slug: str) -> str:
    return "".join(part.capitalize() for part in slug.split("_") if part)


def validate_package(pkg: str) -> str:
    parts = pkg.split(".")
    if not parts or any(not PKG_SEG_RE.match(p) or p in JAVA_KEYWORDS for p in parts):
        raise ValueError(f"Invalid Java package name: {pkg!r}")
    return pkg


def java_string_escape(value: str) -> str:
    return value.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\r", "")


def write_text(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def scaffold(
    slug: str,
    out_dir: Path,
    package: str,
    display_name: str,
    default_sozo_expr: str,
    force: bool,
) -> None:
    if not SLUG_RE.match(slug):
        raise ValueError(
            f"Invalid slug {slug!r}: must match ^[a-z][a-z0-9_]{{1,47}}$ (lowercase letters, digits, _)"
        )
    validate_package(package)
    if not display_name.strip():
        raise ValueError("--display-name must not be blank")
    if out_dir.exists():
        if not out_dir.is_dir():
            raise ValueError(f"Output path exists and is not a directory: {out_dir}")
        if any(out_dir.iterdir()) and not force:
            raise ValueError(f"Output directory is not empty: {out_dir} (pass --force to overwrite)")
    out_dir.mkdir(parents=True, exist_ok=True)

    pascal = to_pascal(slug)
    pkg_path = Path(*package.split("."))
    title_escaped = java_string_escape(display_name.strip())
    sozo_default_escaped = java_string_escape(default_sozo_expr)
    header_tag = slug.upper()[:16]
    header_tag_escaped = java_string_escape(header_tag)

    write_text(
        out_dir / "settings.gradle.kts",
        f"""dependencyResolutionManagement {{
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {{
    mavenCentral()
  }}
}}

rootProject.name = "{slug}-plugin"

val sozoRoot = file(
  providers.gradleProperty("sozoRoot")
    .orElse(providers.environmentVariable("SOZO_ROOT"))
    .getOrElse("{sozo_default_escaped}")
)
includeBuild(sozoRoot.resolve("sozo-plugin-api"))
includeBuild(sozoRoot.resolve("kintsugi"))
includeBuild(sozoRoot.resolve("sozostudio"))
""",
    )

    write_text(
        out_dir / "gradle.properties",
        """org.gradle.jvmargs=-Xmx1024m -Dfile.encoding=UTF-8
org.gradle.caching=true
org.gradle.java.installations.fromEnv=SYLPH_JAVA_HOME,JAVA_HOME
""",
    )

    write_text(
        out_dir / "build.gradle.kts",
        f"""plugins {{
  id("java-library")
  id("maven-publish")
}}

group = "{package}"
version = "0.1.0-SNAPSHOT"

java {{
  toolchain {{
    languageVersion.set(JavaLanguageVersion.of(17))
  }}
}}

tasks.withType<JavaCompile>().configureEach {{
  options.encoding = "UTF-8"
  options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}}

tasks.named<JavaCompile>("compileJava") {{
  options.release.set(17)
}}

tasks.named<JavaCompile>("compileTestJava") {{
  options.release.set(17)
}}

dependencies {{
  api("sozo.plugin:sozo-plugin-api:{SOZO_VERSION}")
  api("sozo.kintsugi:kintsugi:{SOZO_VERSION}")
  api("sozo.sozostudio:sozostudio:{SOZO_VERSION}")
  testImplementation("junit:junit:4.13.2")
}}

tasks.withType<Test>().configureEach {{
  testLogging {{
    events("passed", "skipped", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }}
}}

publishing {{
  publications {{
    create<MavenPublication>("mavenJava") {{
      from(components["java"])
      pom {{
        name.set("{slug}-plugin")
        description.set("External Sozo game plugin for {title_escaped}.")
      }}
    }}
  }}
}}
""",
    )

    write_text(
        out_dir / "src/main/java" / pkg_path / f"{pascal}GamePlugin.java",
        f"""package {package};

import java.util.Collections;
import java.util.List;
import java.util.Map;
import sozo.plugin.api.CompressionCodec;
import sozo.plugin.api.MemoryPoolSpec;
import sozo.plugin.api.RomHeaderUtils;
import sozo.plugin.api.RomMapper;
import sozo.plugin.api.RomProfileAdapter;
import sozo.plugin.api.SozoGamePlugin;

/**
 * Clean-room {{@link SozoGamePlugin}} scaffold for {title_escaped}.
 *
 * <p>Replace {{@link #EXPECTED_TITLE_PREFIX}}, {{@link #matchesRom(byte[])}}, and the memory pool list
 * with the target cartridge's header signature and pool layout.
 */
public final class {pascal}GamePlugin implements SozoGamePlugin {{
  public static final String PLUGIN_ID = "{slug}";
  public static final String EXPECTED_TITLE_PREFIX = "{header_tag_escaped}";
  private static final RomProfileAdapter PROFILE = new Profile();

  @Override
  public String id() {{
    return PLUGIN_ID;
  }}

  @Override
  public String displayName() {{
    return "{title_escaped}";
  }}

  @Override
  public List<String> supportedRevisions() {{
    return List.of("{slug}-1.0");
  }}

  @Override
  public boolean matchesRom(byte[] romBytes) {{
    if (romBytes == null) {{
      return false;
    }}
    byte[] headerless = RomHeaderUtils.stripSmcHeader(romBytes);
    int offset = PROFILE.snesHeaderOffset();
    if (!RomHeaderUtils.hasValidChecksumComplement(headerless, offset)) {{
      return false;
    }}
    String title = RomHeaderUtils.readInternalTitle(headerless, offset).trim();
    return title.startsWith(EXPECTED_TITLE_PREFIX);
  }}

  @Override
  public RomProfileAdapter romProfile() {{
    return PROFILE;
  }}

  private static final class Profile implements RomProfileAdapter {{
    private static final List<MemoryPoolSpec> POOLS =
        List.of(new MemoryPoolSpec("bank00", 0, 0x00000, 0x08000, 0, List.of()));

    @Override
    public RomMapper mapper() {{
      return RomMapper.LOROM;
    }}

    @Override
    public int defaultRomSizeBytes() {{
      return 0x100000;
    }}

    @Override
    public List<MemoryPoolSpec> memoryPools() {{
      return POOLS;
    }}

    @Override
    public Map<String, CompressionCodec> codecs() {{
      return Collections.emptyMap();
    }}
  }}
}}
""",
    )

    write_text(
        out_dir / "src/main/java" / pkg_path / f"{pascal}StudioPlugin.java",
        f"""package {package};

import java.util.List;
import sozo.sozostudio.SozoStudioServer;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.StudioSession;

/**
 * Clean-room {{@link SozoStudioPlugin}} scaffold for {title_escaped}.
 *
 * <p>Override {{@link #createSession(SozoStudioServer.Config)}} and {{@link #loadWebResource(String)}}
 * to mount game-specific editors, IDE resource endpoints, and ROM packing hooks.
 */
public final class {pascal}StudioPlugin implements SozoStudioPlugin {{
  @Override
  public String gameId() {{
    return {pascal}GamePlugin.PLUGIN_ID;
  }}

  @Override
  public String studioTitle() {{
    return "{title_escaped} Studio";
  }}

  @Override
  public String subtitle() {{
    return "External Sozo plugin";
  }}

  @Override
  public String brandAccent() {{
    return "#38bdf8";
  }}

  @Override
  public List<StudioTabSpec> tabs() {{
    return List.of(
        new StudioTabSpec("palettes", "Palettes", "1", "Edit BGR555 palettes and poke CGRAM live."),
        new StudioTabSpec("compare", "A/B Compare", "2", "Compare two live Sylph instances."));
  }}

  @Override
  public List<PaletteTarget> featuredPalettes() {{
    return List.of();
  }}

  @Override
  public List<String> budgetNotes() {{
    return List.of("Keep repacked ROMs within the original cartridge footprint by default.");
  }}

  @Override
  public StudioSession createSession(SozoStudioServer.Config config) {{
    return new StudioSession() {{}};
  }}
}}
""",
    )

    write_text(
        out_dir / "src/main/resources/META-INF/services/sozo.plugin.api.SozoGamePlugin",
        f"{package}.{pascal}GamePlugin\n",
    )
    write_text(
        out_dir / "src/main/resources/META-INF/services/sozo.sozostudio.plugin.SozoStudioPlugin",
        f"{package}.{pascal}StudioPlugin\n",
    )

    write_text(
        out_dir / "src/test/java" / pkg_path / f"{pascal}PluginTest.java",
        f"""package {package};

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ServiceLoader;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.plugin.api.RomHeaderUtils;
import sozo.plugin.api.SozoGamePlugin;
import sozo.sozostudio.SozoStudioServer;
import sozo.sozostudio.plugin.SozoStudioPlugin;

public final class {pascal}PluginTest {{
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void discoversGameAndStudioPluginsViaServiceLoader() throws Exception {{
    SozoGamePlugin game =
        ServiceLoader.load(SozoGamePlugin.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(p -> {pascal}GamePlugin.PLUGIN_ID.equals(p.id()))
            .findFirst()
            .orElse(null);
    assertNotNull("Expected {pascal}GamePlugin service registration", game);
    assertEquals("{title_escaped}", game.displayName());

    byte[] rom = new byte[0x8000];
    int off = game.romProfile().snesHeaderOffset();
    byte[] title = {pascal}GamePlugin.EXPECTED_TITLE_PREFIX.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, rom, off, Math.min(title.length, RomHeaderUtils.TITLE_LENGTH));
    // Checksum complement ^ checksum == 0xFFFF
    rom[off + 0x1C] = 0x34;
    rom[off + 0x1D] = 0x12;
    rom[off + 0x1E] = (byte) (~0x34 & 0xFF);
    rom[off + 0x1F] = (byte) (~0x12 & 0xFF);
    assertTrue(game.matchesRom(rom));

    byte[] headered = new byte[RomHeaderUtils.SMC_HEADER_BYTES + rom.length];
    System.arraycopy(rom, 0, headered, RomHeaderUtils.SMC_HEADER_BYTES, rom.length);
    assertTrue(game.matchesRom(headered));
    assertFalse(game.matchesRom(new byte[0x8000]));

    SozoStudioPlugin studio =
        ServiceLoader.load(SozoStudioPlugin.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(p -> {pascal}GamePlugin.PLUGIN_ID.equals(p.gameId()))
            .findFirst()
            .orElse(null);
    assertNotNull("Expected {pascal}StudioPlugin service registration", studio);
    assertNotNull(studio.createSession(SozoStudioServer.Config.forProject(temp.getRoot().toPath())));
  }}
}}
""",
    )

    write_text(
        out_dir / "kataribe" / slug / "plugin.py",
        f'''"""Kataribe game plugin scaffold for {title_escaped}."""

from __future__ import annotations

from pathlib import Path

from kataribe.plugins import KataribeGamePlugin


def create_plugin(kataribe_root: Path) -> KataribeGamePlugin:
    """Return the {title_escaped} plugin descriptor."""
    return KataribeGamePlugin(
        game_id="{slug}",
        display_name="{title_escaped}",
        namespace_prefixes=("{slug}",),
        default_namespace="{slug}-1.0",
        schemas_dir=kataribe_root / "schemas",
    )
''',
    )

    write_text(
        out_dir / "kataribe" / f"test_{slug}_plugin.py",
        f'''"""Discovery smoke test for the {slug} Kataribe plugin."""

from __future__ import annotations

import unittest
from pathlib import Path

from kataribe.plugins import KataribePluginRegistry


class {pascal}KataribePluginTest(unittest.TestCase):
    def test_discovers_plugin(self) -> None:
        plugin_dir = Path(__file__).resolve().parent
        registry = KataribePluginRegistry.discover(plugin_dir=plugin_dir)
        plugin = registry.resolve(game_id="{slug}")
        self.assertEqual(plugin.game_id, "{slug}")
        self.assertEqual(plugin.default_namespace, "{slug}-1.0")
        self.assertTrue(plugin.matches_namespace("{slug}-1.0"))


if __name__ == "__main__":
    unittest.main()
''',
    )

    manifest = lift_status.make_initial_manifest(
        slug,
        display_name.strip(),
        mapper="LoROM",
        rom_size_bytes=0x100000,
        revisions=[f"{slug}-1.0"],
        schema=2,
    )
    write_text(out_dir / "lift-status.json", json.dumps(manifest, indent=2) + "\n")
    write_text(
        out_dir / "parity/trace-spec.example.json",
        json.dumps(parity_diff.make_example_spec(name=f"{slug}-example"), indent=2) + "\n",
    )
    status_block = lift_status.render_markdown_block(manifest)

    write_text(
        out_dir / "README.md",
        f"""# {display_name.strip()} — Sozo Plugin

External, clean-room plugin workspace generated by `scripts/new_plugin.py`.

## Contents
- `src/main/java/{pkg_path.as_posix()}/{pascal}GamePlugin.java` — `SozoGamePlugin` SPI implementation.
- `src/main/java/{pkg_path.as_posix()}/{pascal}StudioPlugin.java` — `SozoStudioPlugin` SPI implementation.
- `src/main/resources/META-INF/services/` — `ServiceLoader` registrations.
- `kataribe/{slug}/plugin.py` — `KataribeGamePlugin` entry point (`create_plugin`).
- `lift-status.json` — `sozo-lift-status/2` lifting maturity manifest (`L0`–`L7`).
- `parity/trace-spec.example.json` — example `sozo-parity-spec/1` trace comparison spec.

## Lifting Status

{status_block}

Validate and refresh this block after editing `lift-status.json`:

```bash
python3 /path/to/sozo/scripts/lift_status.py validate lift-status.json --strict
python3 /path/to/sozo/scripts/lift_status.py render lift-status.json --update-readme README.md
```

## Build & Test
Point Gradle at your local Sozo checkout via `-PsozoRoot` (or `SOZO_ROOT`):

```bash
/path/to/sozo/sozostudio/gradlew check -PsozoRoot=/path/to/sozo
PYTHONPATH=/path/to/sozo/kataribe/src python3 -m unittest discover -s kataribe
```

Keep copyrighted ROMs, extracted scripts, tilesets, and save states out of version control.
""",
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Scaffold a clean-room external Sozo game plugin workspace."
    )
    parser.add_argument("slug", help="Lowercase plugin slug (e.g. sample_rpg)")
    parser.add_argument("--out", required=True, help="Destination directory for the plugin workspace")
    parser.add_argument(
        "--package",
        default=None,
        help="Java package name (default: io.github.sylphdev.sozo.plugin.<slug>)",
    )
    parser.add_argument(
        "--display-name",
        default=None,
        help="Human-readable plugin display name (default: Title Case of slug)",
    )
    parser.add_argument(
        "--sozo-dir",
        default=None,
        help="Optional path to a local Sozo checkout (stored relative to --out; default: ../sozo)",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="Allow writing into an existing non-empty destination directory",
    )
    args = parser.parse_args(argv)

    slug = args.slug.strip()
    out_dir = Path(args.out).resolve()
    package = args.package.strip() if args.package else f"io.github.sylphdev.sozo.plugin.{slug.replace('_', '')}"
    display_name = args.display_name.strip() if args.display_name else " ".join(
        p.capitalize() for p in slug.split("_") if p
    )
    if args.sozo_dir:
        sozo_path = Path(args.sozo_dir).resolve()
        default_sozo_expr = Path(os.path.relpath(sozo_path, out_dir)).as_posix()
    else:
        default_sozo_expr = "../sozo"

    try:
        scaffold(slug, out_dir, package, display_name, default_sozo_expr, args.force)
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    print(f"Scaffolded Sozo plugin '{slug}' in {out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
