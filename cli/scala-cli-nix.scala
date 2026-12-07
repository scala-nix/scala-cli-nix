//> using scala 3.8.3
//> using scalacOption -no-indent
//> using dep io.get-coursier:interface:1.0.29-M4
//> using dep io.circe::circe-generic::0.14.15
//> using dep io.circe::circe-parser::0.14.15
//> using dep org.typelevel::cats-effect::3.7.0
//> using dep co.fs2::fs2-io::3.13.0
//> using dep com.github.alexarchambault::case-app::2.1.0
//> using dep org.scala-lang.modules::scala-xml::2.4.0
//> using dep org.http4s::http4s-ember-client::0.23.34

import cats.effect.ExitCode
import cats.effect.IO
import cats.effect.Ref
import cats.effect.syntax.all.*
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import caseapp.*
import caseapp.core.RemainingArgs
import caseapp.core.app.Command
import caseapp.core.app.CommandsEntryPoint
import coursierapi.*
import fs2.Stream
import fs2.hashing.{HashAlgorithm, Hashing}
import fs2.io.file.{Files, Path}
import fs2.io.process.ProcessBuilder
import io.circe.{Codec, Decoder, Json, Printer}
import io.circe.parser.parse as parseJson
import io.circe.syntax.*
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.jar.JarFile
import org.http4s.{Request, Status, Uri}
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import scala.jdk.CollectionConverters.*
import scala.xml.{Node, NodeSeq, XML}

// --- JSON model (lockfile) ---

case class ArtifactEntry(url: String, sha256: String) derives Codec.AsObject

case class NativeLockDeps(
    scalaNativeVersion: String,
    toolingDependencies: List[ArtifactEntry]
) derives Codec.AsObject

/** JS-target tooling: the Scala.js linker, resolved as ordinary Coursier JARs
  * so the build can run it on the JVM (`--js-cli-on-jvm`) entirely offline.
  * `scalaJsVersion` is recorded so the build can pass `--js-version` to match
  * the locked linker (and so a version bump shows up as staleness).
  */
case class JsLockDeps(
    scalaJsVersion: String,
    scalaJsCliVersion: String,
    toolingDependencies: List[ArtifactEntry]
) derives Codec.AsObject

case class TestLock(
    sources: List[String],
    resourceDirs: List[String],
    libraryDependencies: List[ArtifactEntry]
) derives Codec.AsObject

case class TargetLock(
    scalaVersion: String,
    platform: String,
    exportHash: String,
    compiler: List[ArtifactEntry],
    libraryDependencies: List[ArtifactEntry],
    native: Option[NativeLockDeps],
    js: Option[JsLockDeps],
    test: Option[TestLock]
) derives Codec.AsObject

case class LockFile(
    version: Int,
    sources: List[String],
    resourceDirs: List[String],
    targets: Map[String, TargetLock]
) derives Codec.AsObject

/** Lockfile shape for the `lock-coords` path: an app packaged straight from
  * Coursier coordinates, no scala-cli sources involved. Discriminated from the
  * scala-cli shape by `kind = "coursier-app"` at the top level; existing files
  * without `kind` are still treated as `kind = "scala-cli"` by the build side
  * (preserves backwards compatibility — no version bump needed).
  *
  * Only JARs are recorded — we don't shell out to scala-cli at build time for
  * this kind, so POMs (needed solely by scala-cli's offline resolver) would be
  * dead weight.
  */
case class CoursierAppLock(
    version: Int,
    kind: String,
    mainClass: String,
    javaOptions: List[String],
    dependencies: List[ArtifactEntry]
) derives Codec.AsObject

/** Test scope of one sbt module. Separate from the module's main scope because
  * the test sources only need to enter the filtered source tree for the test
  * derivation, and the test-only dependencies only need to be in the Coursier
  * cache there.
  */
case class SbtTestLock(
    sources: List[String],
    resourceDirs: List[String],
    libraryDependencies: List[ArtifactEntry]
) derives Codec.AsObject

/** One sbt subproject. Even a single-project build gets exactly one entry here
  * (keyed by its sbt project id), mirroring how the scala-cli path always uses
  * a `targets` map.
  *
  * `packageBin` is `Compile / packageBin / artifactPath` relative to the build
  * root. Taking it from sbt rather than globbing `target/scala-*` after the
  * fact is what makes multi-module builds work: each module's jar is named
  * exactly, so we can collect several without ambiguity.
  *
  * `internalDependencies` is the *transitive* closure of sbt projects this one
  * `dependsOn`, excluding itself. Those modules have to be packaged too — only
  * their jars carry their compiled classes — and they go on the runtime
  * classpath alongside this module's own.
  */
case class SbtModuleLock(
    scalaVersion: String,
    mainClass: Option[String],
    packageBin: String,
    internalDependencies: List[String],
    libraryDependencies: List[ArtifactEntry],
    test: Option[SbtTestLock]
) derives Codec.AsObject

/** One file in sbt's boot directory: where the launcher wants it (`path`,
  * relative to the boot root) and which Maven artifact supplies those bytes.
  *
  * The indirection exists because the launcher does not lay its boot directory
  * out the way Maven names things, and the two sbt generations disagree about
  * how: sbt 1's `lib/` holds *unversioned* `scala-compiler.jar`,
  * `scala-library.jar` and `scala-reflect.jar` next to a versioned
  * `scala-xml_2.12-<v>.jar`, while sbt 2's holds versioned Scala 3 names
  * (`scala3-compiler_3-<v>.jar`, `tasty-core_3-<v>.jar`, ...) next to an
  * unversioned `scala-library.jar`. Reconstructing either from coordinates is
  * guesswork, so `lock-sbt` asks the launcher for its actual file list and
  * recovers each file's origin by matching content hashes against the resolved
  * artifacts.
  */
case class SbtBootFile(path: String, url: String, sha256: String)
    derives Codec.AsObject

/** Toolchain half of an sbt lockfile: everything needed to run real sbt offline
  * inside the Nix sandbox. Deliberately carries nothing project-specific, so
  * that two projects on the same sbt + Scala versions share these exact Nix
  * store paths.
  *
  * Two distinct groupings, and the split matters:
  *   - `bootFiles`: exactly the files the launcher keeps in its boot directory,
  *     at exactly the paths it keeps them. Only resolved winners end up here —
  *     a single evicted or duplicate-artifactId jar in that directory makes
  *     sbt-launch die with sbt#4955.
  *   - `bootCoursierCache`: the *full* transitive set of the
  *     `org.scala-sbt:sbt:<sbtVersion>` resolution (JARs + POMs, including
  *     parent POMs, imported BOMs and evicted versions). This populates
  *     COURSIER_CACHE so sbt's own resolution succeeds offline at update time.
  *     It also covers the meta-build: `project/` is compiled by sbt's own Scala
  *     toolchain, whose compiler and compiler bridge fall out of this same
  *     resolution.
  *
  * `scalaInstance` and `compilerBridge` are full transitive sets with their
  * POMs, unioned across every distinct Scala version used by the build's
  * modules *and* sbt's own `scalaBootVersion` — so a build whose modules
  * disagree on `scalaVersion`, or disagree with sbt's own Scala, still resolves
  * offline.
  *
  * `launcherJar` is `org.scala-sbt:sbt-launch:<sbtVersion>`, which we exec
  * directly: nixpkgs' `sbt` is bundled with one specific Scala bootstrap
  * version and reaches for the network whenever a project's `sbt.version`
  * points elsewhere.
  */
case class SbtToolchainLock(
    sbtVersion: String,
    scalaBootVersion: String,
    launcherJar: ArtifactEntry,
    bootFiles: List[SbtBootFile],
    bootCoursierCache: List[ArtifactEntry],
    scalaInstance: List[ArtifactEntry],
    compilerBridge: List[ArtifactEntry]
) derives Codec.AsObject

/** Lockfile shape for the `lock-sbt` path, discriminated by `kind = "sbt"`.
  *
  * There is no `targets` map: an sbt build picks its own platform and Scala
  * version from `build.sbt`, so there is nothing for us to cross-build over.
  * `modules` takes its place, keyed by sbt project id.
  *
  * `sources` and `resourceDirs` are the *union* of every module's main scope,
  * because sbt loads and may compile the whole build even when asked for one
  * module. Test sources stay per-module under `modules.<id>.test`.
  *
  * `pluginDependencies` is the meta-build's plugin closure (empty when the
  * project has no `project/plugins.sbt`). It is project-specific, so it sits
  * here rather than in `sbt` where it would break toolchain sharing.
  *
  * `extraDependencies` is the resolved closure of what the `scanKeys` held
  * (`lock-sbt --scan-key`): artifacts a plugin resolves at task time, outside
  * any module's `update`. They go into the sandbox's Coursier cache but never
  * onto an app's runtime classpath. `scanKeys` is recorded so that a later
  * `lock-sbt` without `--scan-key` scans the same keys again.
  */
case class SbtLockFile(
    version: Int,
    kind: String,
    sources: List[String],
    resourceDirs: List[String],
    modules: Map[String, SbtModuleLock],
    pluginDependencies: List[ArtifactEntry],
    scanKeys: List[String],
    extraDependencies: List[ArtifactEntry],
    sbt: SbtToolchainLock
) derives Codec.AsObject

case class ExportArtifactId(fullName: String) derives Decoder

case class ExportDependency(
    groupId: String,
    artifactId: ExportArtifactId,
    version: String
) derives Decoder

case class ExportScope(
    sources: List[String],
    resourceDirs: List[String],
    dependencies: List[ExportDependency],
    /** Deps scala-cli adds to this scope's Coursier resolution beyond what the
      * user declared (JVM test-runner, Native runtime libs, Native
      * test-interface, JS runtime libs, etc.). Populated by `export --json`
      * since the upstream commit "Expose per-scope injected deps in export
      * --json"; older scala-cli versions leave the field absent (decoded as
      * Nil) and we fall back to the hand-rolled injection in `computeLock`.
      */
    injectedDependencies: List[ExportDependency],
    resolvers: List[String]
)
object ExportScope {
  given Decoder[ExportScope] = Decoder.instance { c =>
    for {
      sources <- c.get[List[String]]("sources")
      resourceDirs <- c.getOrElse[List[String]]("resourceDirs")(Nil)
      deps <- c.getOrElse[List[ExportDependency]]("dependencies")(Nil)
      injected <- c.getOrElse[List[ExportDependency]]("injectedDependencies")(
        Nil
      )
      resolvers <- c.getOrElse[List[String]]("resolvers")(Nil)
    } yield ExportScope(sources, resourceDirs, deps, injected, resolvers)
  }
}

case class NativeOptionsExport(
    scalaNativeVersion: String,
    toolingDependencies: List[ExportDependency]
) derives Decoder

case class JsOptionsExport(
    scalaJsVersion: String,
    scalaJsCliVersion: String,
    toolingDependencies: List[ExportDependency]
) derives Decoder

case class ExportInfo(
    scalaVersion: String,
    platform: Option[String],
    nativeOptions: Option[NativeOptionsExport],
    jsOptions: Option[JsOptionsExport],
    scopes: Map[String, ExportScope]
) derives Decoder

// --- Console helpers ---

object C {
  val bold = "\u001b[1m"
  val green = "\u001b[0;32m"
  val blue = "\u001b[0;34m"
  val yellow = "\u001b[0;33m"
  val red = "\u001b[0;31m"
  val dim = "\u001b[2m"
  val reset = "\u001b[0m"
}

def info(msg: String): IO[Unit] =
  IO.consoleForIO.errorln(s"${C.blue}ℹ${C.reset}  $msg")
def success(msg: String): IO[Unit] =
  IO.consoleForIO.errorln(s"${C.green}✔${C.reset}  $msg")
def step(msg: String): IO[Unit] =
  IO.consoleForIO.errorln(s"${C.bold}▶ $msg${C.reset}")
def warn(msg: String): IO[Unit] =
  IO.consoleForIO.errorln(s"${C.yellow}⚠${C.reset}  $msg")
def error(msg: String): IO[Unit] =
  IO.consoleForIO.errorln(s"${C.red}✖${C.reset}  $msg")
def errln(msg: String): IO[Unit] = IO.consoleForIO.errorln(msg)

// --- Hashing ---

/** Persisted entry for a hashed file. `size`+`mtime` form a cheap freshness
  * stamp: if either differs from the file's current attributes, we recompute.
  * Coursier-cached artifacts at non-SNAPSHOT coordinates are immutable, so this
  * is overwhelmingly cache-hit territory; SNAPSHOTs and re-downloads still get
  * the right answer because their mtime changes.
  */
case class HashCacheEntry(size: Long, mtime: Long, sha256: String)
    derives Codec.AsObject

case class HashCacheFile(version: Int, entries: Map[String, HashCacheEntry])
    derives Codec.AsObject

private val HashCacheVersion = 1

case class HashCacheStats(hits: Int, misses: Int)

class HashCache(
    state: Ref[IO, Map[String, HashCacheEntry]],
    stats: Ref[IO, HashCacheStats],
    val location: Path
) {
  def get(path: Path): IO[String] =
    Files[IO].getBasicFileAttributes(path).flatMap { attrs =>
      val key = path.toString
      val size = attrs.size
      val mtime = attrs.lastModifiedTime.toMillis
      state.get.flatMap { m =>
        m.get(key) match {
          case Some(e) if e.size == size && e.mtime == mtime =>
            stats.update(s => s.copy(hits = s.hits + 1)).as(e.sha256)
          case _ =>
            computeSha256(path).flatTap { hash =>
              state.update(
                _.updated(key, HashCacheEntry(size, mtime, hash))
              ) *>
                stats.update(s => s.copy(misses = s.misses + 1))
            }
        }
      }
    }

  def currentStats: IO[HashCacheStats] = stats.get

  def save: IO[Unit] =
    state.get
      .flatMap { entries =>
        val payload = HashCacheFile(HashCacheVersion, entries)
        val parent = location.parent.getOrElse(location)
        Files[IO].createDirectories(parent) *>
          writeFile(location, lockfilePrinter.print(payload.asJson) + "\n")
      }
      .attempt
      .void
}

private def computeSha256(path: Path): IO[String] =
  Files[IO]
    .readAll(path)
    .through(Hashing[IO].hash(HashAlgorithm.SHA256))
    .compile
    .lastOrError
    .map(h => Base64.getEncoder.encodeToString(h.bytes.toArray))

object HashCache {

  /** Resolve the on-disk cache location, honoring `XDG_CACHE_HOME` and falling
    * back to `~/.cache/scala-cli-nix/hashes.json`.
    */
  def defaultLocation: IO[Path] = IO {
    val xdg = sys.env.get("XDG_CACHE_HOME").filter(_.nonEmpty)
    val base = xdg.getOrElse(sys.props("user.home") + "/.cache")
    Path(base) / "scala-cli-nix" / "hashes.json"
  }

  /** Load the cache from `location`. Missing or unparseable files give an empty
    * cache — never fatal.
    */
  def load(location: Path): IO[HashCache] =
    for {
      entries <- Files[IO]
        .exists(location)
        .flatMap {
          case false => IO.pure(Map.empty[String, HashCacheEntry])
          case true  =>
            readFile(location).attempt.map {
              case Right(content) =>
                parseJson(content)
                  .flatMap(_.as[HashCacheFile])
                  .toOption
                  .filter(_.version == HashCacheVersion)
                  .map(_.entries)
                  .getOrElse(Map.empty)
              case Left(_) => Map.empty
            }
        }
      stateRef <- Ref.of[IO, Map[String, HashCacheEntry]](entries)
      statsRef <- Ref.of[IO, HashCacheStats](HashCacheStats(0, 0))
    } yield new HashCache(stateRef, statsRef, location)
}

def sha256Base64(path: Path)(using cache: HashCache): IO[String] =
  cache.get(path)

def sha1Hex(s: String): String =
  Hashing
    .hashPureStream(HashAlgorithm.SHA1, Stream.emits(s.getBytes("UTF-8")))
    .bytes
    .toArray
    .map("%02x".format(_))
    .mkString

// --- Process helpers ---

/** Run a process and capture stdout as a string. Stderr is forwarded to our
  * stderr.
  */
def exec(command: String, args: String*): IO[String] =
  ProcessBuilder(command, args.toList)
    .spawn[IO]
    .use { proc =>
      val stdout = proc.stdout.through(fs2.text.utf8.decode).compile.string
      val stderr = proc.stderr.through(fs2.io.stderr[IO]).compile.drain
      (stdout, stderr).parTupled.flatMap { case (out, _) =>
        proc.exitValue.flatMap { code =>
          IO.raiseError(
            new RuntimeException(s"$command exited with code $code")
          ).whenA(code != 0)
            .as(out)
        }
      }
    }

/** Run a process, discard output, return exit code. */
def execCode(command: String, args: String*): IO[Int] =
  ProcessBuilder(command, args.toList)
    .spawn[IO]
    .use { proc =>
      proc.stdout.compile.drain *>
        proc.stderr.compile.drain *>
        proc.exitValue
    }

// --- File helpers ---

def writeFile(path: Path, content: String): IO[Unit] =
  Stream
    .emit(content)
    .through(Files[IO].writeUtf8(path))
    .compile
    .drain

def readFile(path: Path): IO[String] =
  Files[IO].readUtf8(path).compile.string

def absolutePath(s: String): IO[Path] = {
  val p = Path(s)
  if (p.isAbsolute) IO.pure(p)
  else Files[IO].currentWorkingDirectory.map(_ / p)
}

// --- Coursier helpers ---

/** Extra Maven repositories to add to every Coursier fetch — populated from
  * `//> using repository` directives (read from scala-cli's export JSON) on the
  * `lock` path, and from `--repository` flags on `lock-coords`. Maven Central
  * is always implicitly included by Coursier's defaults unless `noDefaults` is
  * true (set by `--no-default-repositories` on `lock-coords`); we only add the
  * non-default repos otherwise.
  *
  * When `noDefaults = true`, `urls` replaces the full repository list
  * (ivy2Local + Maven Central are not included), so all artifacts must be
  * reachable from the explicitly-listed repos. Useful when everything is
  * mirrored in a private Artifactory/Nexus instance and Maven Central should
  * not be contacted.
  *
  * Credentials are loaded by Coursier itself from
  * `~/.config/coursier/credentials.properties` (and `COURSIER_CREDENTIALS` /
  * `COURSIER_CONFIG_DIR`), so we don't have to wire them through.
  */
case class Repos(urls: List[String], noDefaults: Boolean = false) {
  def mavenRepositories: List[MavenRepository] =
    urls.distinct.map(MavenRepository.of(_))
}
object Repos {
  val empty: Repos = Repos(Nil)
}

/** Filter scala-cli's `resolvers[]` (from `export --json`) down to extra Maven
  * repos worth passing to Coursier:
  *
  *   - Only `http(s)://` URLs — Ivy / local-file resolvers can't be expressed
  *     through `coursierapi.MavenRepository`, and local user caches aren't
  *     reproducible inputs anyway.
  *   - Maven Central is dropped because Coursier's defaults already include it;
  *     re-adding it would log a duplicate.
  *   - Order is preserved, duplicates removed.
  */
def extraRepoUrlsFromResolvers(resolvers: List[String]): List[String] = {
  val mavenCentralUrl = "https://repo1.maven.org/maven2"
  resolvers
    .filter(url => url.startsWith("https://") || url.startsWith("http://"))
    .filterNot(_.stripSuffix("/") == mavenCentralUrl)
    .distinct
}

def fetchArtifacts(
    deps: Dependency*
)(using repos: Repos): IO[List[(Artifact, File)]] =
  fetchArtifactsForced(Nil, deps*)

/** Like `fetchArtifacts`, but pins `(group, artifact) -> version` during
  * resolution. Used for the Scala.js linker, where `scalajs-linker_2.13` must
  * be forced to the project's Scala.js version (mirrors scala-cli's own
  * `ScalaJsLinker.linkerCommand`); otherwise Coursier resolves whatever the
  * `scalajscli_2.13` POM happens to pin and the linked output can diverge from
  * a real `scala-cli package --js` run.
  */
def fetchArtifactsForced(
    forced: List[(String, String, String)],
    deps: Dependency*
)(using repos: Repos): IO[List[(Artifact, File)]] =
  IO.blocking {
    val base = Fetch.create().addDependencies(deps*)
    val withRepos =
      if (repos.noDefaults)
        base.withRepositories(repos.mavenRepositories*)
      else
        repos.mavenRepositories match {
          case Nil => base
          case rs  => base.addRepositories(rs*)
        }
    val withForced =
      if (forced.isEmpty) withRepos
      else {
        val params = forced.foldLeft(ResolutionParams.create()) {
          case (p, (g, a, v)) => p.forceVersion(Module.of(g, a), v)
        }
        withRepos.withResolutionParams(params)
      }
    val result = withForced.fetchResult()
    result.getArtifacts().asScala.toList.map(e => (e.getKey, e.getValue))
  }

val cacheDir: File = Cache.create().getLocation()
val cachePath: Path = Path.fromNioPath(cacheDir.toPath)

def cachePathForUrlIn(root: Path, url: String): Path = {
  val relative = url.replaceFirst("://", "/").replace("+", "%2B")
  root / relative
}

def cacheFileForUrl(url: String): File = {
  val relative = url.replaceFirst("://", "/").replace("+", "%2B")
  File(cacheDir, relative)
}

def cachePathForUrl(url: String): Path =
  Path.fromNioPath(cacheFileForUrl(url).toPath)

private def existingCachePath(url: String, root: Path): IO[Option[Path]] = {
  val primary = cachePathForUrlIn(root, url)
  Files[IO].exists(primary).flatMap {
    case true                       => IO.pure(Some(primary))
    case false if root != cachePath =>
      val fallback = cachePathForUrlIn(cachePath, url)
      Files[IO].exists(fallback).map(Option.when(_)(fallback))
    case false => IO.pure(None)
  }
}

def findPomForJarIn(jarUrl: String, root: Path): IO[Option[Path]] =
  if (!jarUrl.endsWith(".jar")) IO.pure(None)
  else {
    val directPomUrl = jarUrl.stripSuffix(".jar") + ".pom"
    existingCachePath(directPomUrl, root).flatMap {
      case some @ Some(_) => IO.pure(some)
      case None           =>
        // Classifier JAR: .../artifactId/version/artifactId-version-classifier.jar
        val jarPath = cachePathForUrlIn(root, jarUrl)
        val candidate = for {
          dir <- jarPath.parent
          artifactDir <- dir.parent
          version = dir.fileName.toString
          artifactId = artifactDir.fileName.toString
        } yield (dir / s"$artifactId-$version.pom", s"$artifactId-$version.pom")
        candidate match {
          case None                     => IO.pure(None)
          case Some((basePom, pomName)) =>
            Files[IO].exists(basePom).flatMap {
              case true                       => IO.pure(Some(basePom))
              case false if root != cachePath =>
                cachePathForUrl(jarUrl).parent match {
                  case None              => IO.pure(None)
                  case Some(fallbackDir) =>
                    val fallbackBase = fallbackDir / pomName
                    Files[IO]
                      .exists(fallbackBase)
                      .map(Option.when(_)(fallbackBase))
                }
              case false => IO.pure(None)
            }
        }
    }
  }

def findPomForJar(jarUrl: String): IO[Option[Path]] =
  findPomForJarIn(jarUrl, cachePath)

/** Derive the sibling Ivy descriptor URL for an Ivy-layout JAR URL
  * (`.../<rev>/jars/<name>.jar` -> `.../<rev>/ivys/ivy.xml`).
  */
def ivyXmlUrlForJar(jarUrl: String): Option[String] = {
  val idx = jarUrl.lastIndexOf("/jars/")
  if (idx < 0 || !jarUrl.endsWith(".jar")) None
  else Some(jarUrl.substring(0, idx) + "/ivys/ivy.xml")
}

def findIvyXmlForJarIn(jarUrl: String, root: Path): IO[Option[(String, Path)]] =
  ivyXmlUrlForJar(jarUrl) match {
    case None         => IO.pure(None)
    case Some(ivyUrl) =>
      existingCachePath(ivyUrl, root).map(_.map(p => (ivyUrl, p)))
  }

/** Map a local file inside a Coursier cache root back to its `http://` or
  * `https://` URL. Returns `None` if `file` lies outside `root` or is not under
  * an HTTP(S) protocol directory (e.g. `file://` local artifacts).
  */
def urlForCachePathIn(root: Path, file: Path): Option[String] = {
  val prefix = root.toString.stripSuffix("/") + "/"
  val fileStr = file.toString
  if (!fileStr.startsWith(prefix)) None
  else {
    val relative = fileStr.stripPrefix(prefix)
    val slash = relative.indexOf('/')
    if (slash <= 0) None
    else {
      val proto = relative.substring(0, slash)
      val rest = relative.substring(slash + 1).replace("%2B", "+")
      Option.when((proto == "https" || proto == "http") && rest.nonEmpty)(
        s"$proto://$rest"
      )
    }
  }
}

def urlForCachePath(file: Path): String = {
  val relative = file.toString.stripPrefix(cachePath.toString + "/")
  val proto = relative.takeWhile(_ != '/')
  val rest = relative.drop(proto.length + 1).replace("%2B", "+")
  s"$proto://$rest"
}

/** Parse a POM as XML. Throws on malformed XML — POMs in the Coursier cache are
  * well-formed by construction.
  */
private def loadPom(content: String): Node = XML.loadString(content)

private def childText(parent: NodeSeq, label: String): Option[String] =
  (parent \ label).headOption.map(_.text.trim).filter(_.nonEmpty)

private def parseGAV(node: NodeSeq): Option[(String, String, String)] =
  for {
    g <- childText(node, "groupId")
    a <- childText(node, "artifactId")
    v <- childText(node, "version")
  } yield (g, a, v)

def parseParent(content: String): Option[(String, String, String)] =
  (loadPom(content) \ "parent").headOption.flatMap(parseGAV(_))

def extractParent(pomPath: Path): IO[Option[(String, String, String)]] =
  readFile(pomPath).map(parseParent)

/** Given a POM URL and its coordinates, derive the repository base URL by
  * stripping the Maven layout suffix
  * `<groupPath>/<artifact>/<version>/<artifact>-<version>.pom`. Returns `""`
  * when the URL doesn't match (e.g. classifier'd POM, non-Maven repo layout) —
  * treated as "skip" by downstream callers.
  */
def repoBaseFromCoords(
    pomUrl: String,
    groupId: String,
    artifactId: String,
    version: String
): String = {
  val groupPath = groupId.replace('.', '/')
  val suffix = s"$groupPath/$artifactId/$version/$artifactId-$version.pom"
  if (pomUrl.endsWith(suffix)) pomUrl.dropRight(suffix.length)
  else ""
}

/** Parse the POM's <properties> block (top-level only) into a name->value map.
  * Values may themselves contain placeholders (`${name}`) that resolve against
  * properties higher in the parent chain — caller is responsible for combining
  * maps and resolving recursively if needed.
  */
def parseProperties(content: String): Map[String, String] =
  (loadPom(content) \ "properties").headOption
    .map { props =>
      props.child.collect { case e: scala.xml.Elem =>
        e.label -> e.text.trim
      }.toMap
    }
    .getOrElse(Map.empty)

/** Substitute `${name}` placeholders in `value` using `props`. Resolves
  * indirections by re-substituting until stable or until a fixed iteration cap
  * is hit. Unresolved placeholders are left intact.
  */
def substituteProperties(value: String, props: Map[String, String]): String = {
  val placeholder = "\\$\\{([^}]+)\\}".r
  def step(s: String): String =
    placeholder.replaceAllIn(
      s,
      m =>
        java.util.regex.Matcher
          .quoteReplacement(props.getOrElse(m.group(1), m.matched))
    )
  Iterator
    .iterate(value)(step)
    .sliding(2)
    .find(p => p.head == p.last)
    .map(_.head)
    .getOrElse(value)
}

/** Best-effort POM coordinate extraction. Falls back to <parent>'s groupId and
  * version when the POM itself doesn't redeclare them.
  */
def parsePomCoords(content: String): Option[(String, String, String)] = {
  val root = loadPom(content)
  val parent = (root \ "parent").headOption
  val artifactId = childText(root, "artifactId")
  val groupId =
    childText(root, "groupId").orElse(parent.flatMap(childText(_, "groupId")))
  val version =
    childText(root, "version").orElse(parent.flatMap(childText(_, "version")))
  (groupId, artifactId, version).tupled
}

/** Repo base for a POM, derived by parsing its coordinates from the POM content
  * and matching against `pomUrl`. Returns `""` when coords can't be parsed or
  * the URL doesn't follow Maven layout.
  */
def repoBaseForPom(pomPath: Path, pomUrl: String): IO[String] =
  readFile(pomPath).map { content =>
    parsePomCoords(content) match {
      case Some((g, a, v)) => repoBaseFromCoords(pomUrl, g, a, v)
      case None            => ""
    }
  }

/** Walk a POM's parent chain and merge their <properties> blocks, with
  * descendants overriding ancestors (Maven inheritance semantics). The POM at
  * `pomPath` is included.
  */
def collectAccumulatedProperties(
    pomPath: Path,
    repoBase: String,
    root: Path = cachePath
): IO[Map[String, String]] = {
  def loop(
      current: Path,
      acc: Map[String, String]
  ): IO[Map[String, String]] =
    readFile(current).flatMap { content =>
      // Parent's properties go in first so child's override on conflict.
      val ownProps = parseProperties(content)
      extractParent(current).flatMap {
        case Some((g, a, v)) if repoBase.nonEmpty =>
          val groupPath = g.replace('.', '/')
          val parentUrl = s"$repoBase$groupPath/$a/$v/$a-$v.pom"
          existingCachePath(parentUrl, root).flatMap {
            case Some(parentPath) =>
              loop(parentPath, acc).map(parentAcc => parentAcc ++ ownProps)
            case None => IO.pure(acc ++ ownProps)
          }
        case _ => IO.pure(acc ++ ownProps)
      }
    }
  loop(pomPath, Map.empty)
}

def collectParentPoms(
    pomPath: Path,
    repoBase: String,
    root: Path = cachePath
)(using HashCache): IO[List[ArtifactEntry]] = {
  def loop(current: Path, acc: List[ArtifactEntry]): IO[List[ArtifactEntry]] =
    extractParent(current).flatMap {
      case Some((groupId, artifactId, version)) if repoBase.nonEmpty =>
        val groupPath = groupId.replace('.', '/')
        val url =
          s"$repoBase$groupPath/$artifactId/$version/$artifactId-$version.pom"
        existingCachePath(url, root).flatMap {
          case Some(parentPomPath) =>
            sha256Base64(parentPomPath).flatMap { hash =>
              loop(parentPomPath, ArtifactEntry(url, hash) :: acc)
            }
          case None =>
            IO.pure(acc.reverse)
        }
      case _ =>
        IO.pure(acc.reverse)
    }
  loop(pomPath, Nil)
}

/** Capture POM-only artifacts imported as BOMs in the given POM's
  * <dependencyManagement>. Recursively follows the BOM's own parent chain and
  * any nested BOM imports. Returns an empty list when the BOM POM is absent
  * from the Coursier cache (e.g. because Coursier didn't end up needing it
  * during lock-time resolution).
  */
/** Collect all (g,a,v) BOM imports declared by `pomPath` and any POM in its
  * parent chain, with property substitution at each level using that level's
  * accumulated properties.
  */
private def collectBomCoordsFromChain(
    pomPath: Path,
    repoBase: String,
    root: Path = cachePath
): IO[List[(String, String, String)]] = {
  def loop(
      current: Path,
      acc: List[(String, String, String)]
  ): IO[List[(String, String, String)]] =
    for {
      content <- readFile(current)
      props <- collectAccumulatedProperties(current, repoBase, root)
      projectVersion = parsePomVersion(content)
      boms = parseImportedBoms(content, projectVersion, props)
      next <- extractParent(current).flatMap {
        case Some((g, a, v)) if repoBase.nonEmpty =>
          val groupPath = g.replace('.', '/')
          val parentUrl = s"$repoBase$groupPath/$a/$v/$a-$v.pom"
          existingCachePath(parentUrl, root).flatMap {
            case Some(parentPath) => loop(parentPath, acc ++ boms)
            case None             => IO.pure(acc ++ boms)
          }
        case _ => IO.pure(acc ++ boms)
      }
    } yield next
  loop(pomPath, Nil)
}

def collectImportedBoms(
    pomPath: Path,
    repoBase: String,
    visited: Set[String] = Set.empty,
    root: Path = cachePath
)(using HashCache): IO[List[ArtifactEntry]] =
  if (repoBase.isEmpty) IO.pure(Nil)
  else
    collectBomCoordsFromChain(pomPath, repoBase, root).flatMap { boms =>
      boms.distinct
        .foldLeftM((List.empty[ArtifactEntry], visited)) {
          case ((acc, seen), (g, a, v)) =>
            val key = s"$g:$a:$v"
            if (seen.contains(key)) IO.pure((acc, seen))
            else {
              val groupPath = g.replace('.', '/')
              val url = s"$repoBase$groupPath/$a/$v/$a-$v.pom"
              existingCachePath(url, root).flatMap {
                case None             => IO.pure((acc, seen + key))
                case Some(bomPomPath) =>
                  for {
                    hash <- sha256Base64(bomPomPath)
                    bomEntry = ArtifactEntry(url, hash)
                    parents <- collectParentPoms(bomPomPath, repoBase, root)
                    nestedSeen = seen + key
                    nested <- collectImportedBoms(
                      bomPomPath,
                      repoBase,
                      nestedSeen,
                      root
                    )
                  } yield (acc ++ (bomEntry :: parents) ++ nested, nestedSeen)
              }
            }
        }
        .map(_._1)
    }

/** Pure version of extractDeclaredDeps. Returns (groupId, artifactId, version)
  * tuples for each <dependency> in the POM's <dependencies> section. Excludes
  * deps inside <dependencyManagement>. May include unresolved property
  * placeholders like ${project.version} — caller filters those out.
  *
  * A `<dependency>` with no `<version>` inherits it from an ancestor POM's
  * `<dependencyManagement>`, which this function cannot see. Those are returned
  * with the empty string as version; the caller resolves them via
  * `collectAccumulatedDependencyManagement`.
  */
def parseDeclaredDeps(pomContent: String): List[(String, String, String)] = {
  val root = loadPom(pomContent)
  (root \ "dependencies" \ "dependency").toList.flatMap { dep =>
    for {
      g <- childText(dep, "groupId")
      a <- childText(dep, "artifactId")
    } yield (g, a, childText(dep, "version").getOrElse(""))
  }
}

def extractDeclaredDeps(pomPath: Path): IO[List[(String, String, String)]] =
  readFile(pomPath).map(parseDeclaredDeps)

/** `(groupId, artifactId) -> version` entries from a POM's own
  * `<dependencyManagement>`, excluding `<scope>import</scope>` BOMs (those are
  * handled by `parseImportedBoms` / `collectImportedBoms`).
  */
def parseDependencyManagement(
    pomContent: String,
    properties: Map[String, String] = Map.empty
): Map[(String, String), String] = {
  val root = loadPom(pomContent)
  val entries = root \ "dependencyManagement" \ "dependencies" \ "dependency"
  entries.toList.flatMap { dep =>
    val isImport = childText(dep, "scope").contains("import")
    if (isImport) Nil
    else
      parseGAV(dep).toList.flatMap { (g, a, v) =>
        val resolved = substituteProperties(v, properties)
        Option.when(!resolved.contains("$"))(((g, a), resolved))
      }
  }.toMap
}

/** Walk a POM's `<parent>` chain and merge every `<dependencyManagement>`
  * section into one `(groupId, artifactId) -> version` map, descendants
  * overriding ancestors.
  *
  * This exists because many POMs declare `<dependency>` blocks with no
  * `<version>` — the version is inherited from an ancestor's
  * `<dependencyManagement>`. Without this walk those deps are silently dropped
  * from the lockfile and offline resolution later fails on them (the concrete
  * case that forced it: `jackson-annotations:2.12.1.pom`, needed by sbt's
  * lm-coursier on Linux).
  *
  * Imported BOMs are deliberately *not* expanded here; `collectImportedBoms`
  * already walks those.
  */
def collectAccumulatedDependencyManagement(
    pomPath: Path,
    repoBase: String,
    root: Path = cachePath
): IO[Map[(String, String), String]] = {
  def loop(
      current: Path,
      acc: Map[(String, String), String]
  ): IO[Map[(String, String), String]] =
    readFile(current).flatMap { content =>
      val props = parseProperties(content)
      val own = parseDependencyManagement(content, props)
      extractParent(current).flatMap {
        case Some((g, a, v)) if repoBase.nonEmpty =>
          val groupPath = g.replace('.', '/')
          val parentUrl = s"$repoBase$groupPath/$a/$v/$a-$v.pom"
          existingCachePath(parentUrl, root).flatMap {
            case Some(parentPath) => loop(parentPath, acc).map(_ ++ own)
            case None             => IO.pure(acc ++ own)
          }
        case _ => IO.pure(acc ++ own)
      }
    }
  loop(pomPath, Map.empty)
}

/** Top-level POM version. Falls back to the parent's <version> when missing
  * (POM inherits the version from its parent).
  */
def parsePomVersion(pomContent: String): Option[String] = {
  val root = loadPom(pomContent)
  childText(root, "version").orElse {
    (root \ "parent").headOption.flatMap(childText(_, "version"))
  }
}

/** Returns BOM imports declared inside <dependencyManagement>: deps with
  * <scope>import</scope> (typically also <type>pom</type>). Resolves
  * `${project.version}` against the containing POM's version when known.
  */
def parseImportedBoms(
    pomContent: String,
    projectVersion: Option[String],
    properties: Map[String, String] = Map.empty
): List[(String, String, String)] = {
  val root = loadPom(pomContent)
  val effectiveProps =
    properties ++ projectVersion.map("project.version" -> _).toMap
  val deps = root \ "dependencyManagement" \ "dependencies" \ "dependency"
  deps.toList.flatMap { dep =>
    val isImport = childText(dep, "scope").contains("import")
    if (!isImport) Nil
    else
      parseGAV(dep).toList.flatMap { (g, a, v) =>
        val resolved = substituteProperties(v, effectiveProps)
        Option.when(!resolved.contains("$"))((g, a, resolved))
      }
  }
}

/** Walk all resolved POMs to find declared deps and fetch their JAR + POM
  * individually. This captures evicted versions that scala-cli (or sbt's
  * lm-coursier) may try to fetch during offline resolution.
  *
  * Each declared dep is fetched as its own resolution. Unlike
  * `withTransitive(false)` which fails on some artifacts in the Coursier
  * interface, this works reliably. Failures are tolerated (e.g. for
  * placeholder/marker artifacts).
  *
  * Deps declared without a `<version>` get theirs from the accumulated
  * `<dependencyManagement>` of the POM and its ancestors; see
  * `collectAccumulatedDependencyManagement`.
  */
def collectDeclaredPoms(
    resolvedPoms: List[(Path, String)],
    resolvedUrls: Set[String],
    root: Path = cachePath
)(using HashCache, Repos): IO[List[ArtifactEntry]] =
  resolvedPoms
    .flatTraverse { (pomPath, pomUrl) =>
      for {
        content <- readFile(pomPath)
        repoBase <- repoBaseForPom(pomPath, pomUrl)
        depMgmt <- collectAccumulatedDependencyManagement(
          pomPath,
          repoBase,
          root
        )
        declared = parseDeclaredDeps(content)
        withVersion = declared.flatMap { (g, a, v) =>
          val resolved = if (v.isEmpty) depMgmt.get((g, a)) else Some(v)
          resolved.map(rv => (g, a, rv))
        }
      } yield withVersion
    }
    .flatMap { allDeclared =>
      val candidates = allDeclared.distinct
        .filterNot { (_, _, v) => v.contains("$") }
        // Skip resolved winners (their JAR URL would already appear in resolvedUrls)
        .filterNot { (g, a, v) =>
          resolvedUrls.exists { u =>
            u.contains(s"${g.replace('.', '/')}/$a/$v/")
          }
        }

      candidates.flatTraverse { (g, a, v) =>
        val dep = Dependency.of(g, a, v)
        fetchArtifacts(dep).attempt.flatMap {
          case Right(arts) => collectEntriesNoRecurse(arts)
          case Left(_)     => IO.pure(List.empty[ArtifactEntry])
        }
      }
    }

/** Like collectEntries but does not recursively walk declared deps (avoids
  * infinite loop).
  */
def collectEntriesNoRecurse(
    artifacts: List[(Artifact, File)]
)(using HashCache, Repos): IO[List[ArtifactEntry]] =
  artifacts
    .flatTraverse { (artifact, file) =>
      val url = artifact.getUrl
      val artifactPath = Path.fromNioPath(file.toPath)

      sha256Base64(artifactPath).flatMap { jarHash =>
        val jarEntry = ArtifactEntry(url, jarHash)

        findPomForJar(url).flatMap {
          case None =>
            findIvyXmlForJarIn(url, cachePath).flatMap {
              case None                    => IO.pure(List(jarEntry))
              case Some((ivyUrl, ivyPath)) =>
                sha256Base64(ivyPath)
                  .map(h => List(jarEntry, ArtifactEntry(ivyUrl, h)))
            }
          case Some(pomPath) =>
            val pomUrl = {
              val direct = url.replaceFirst("\\.jar$", ".pom")
              if (cachePathForUrl(direct).toString == pomPath.toString) direct
              else urlForCachePath(pomPath)
            }
            sha256Base64(pomPath).flatMap { pomHash =>
              for {
                repoBase <- repoBaseForPom(pomPath, pomUrl)
                parentEntries <- collectParentPoms(pomPath, repoBase)
                bomEntries <- collectImportedBoms(pomPath, repoBase)
              } yield jarEntry :: ArtifactEntry(
                pomUrl,
                pomHash
              ) :: parentEntries ++ bomEntries
            }
        }
      }
    }
    .map(_.distinctBy(_.url).sortBy(_.url))

/** General entry collector taking `(url, localFile)` pairs directly — used both
  * by Coursier-fetched `collectEntries` and by sbt plugin reports whose jars
  * are already sitting in the Coursier cache.
  */
def collectEntriesFromFiles(
    artifacts: List[(String, Path)],
    root: Path = cachePath,
    keepDeclaredJars: Boolean = true
)(using HashCache, Repos): IO[List[ArtifactEntry]] = {
  val resolved: IO[(List[ArtifactEntry], List[(Path, String)])] =
    artifacts.foldLeftM(
      (List.empty[ArtifactEntry], List.empty[(Path, String)])
    ) { case ((entries, poms), (url, artifactPath)) =>
      sha256Base64(artifactPath).flatMap { jarHash =>
        val jarEntry = ArtifactEntry(url, jarHash)

        findPomForJarIn(url, root).flatMap {
          case None =>
            findIvyXmlForJarIn(url, root).flatMap {
              case None => IO.pure((jarEntry :: entries, poms))
              case Some((ivyUrl, ivyPath)) =>
                sha256Base64(ivyPath).map { ivyHash =>
                  (
                    jarEntry :: ArtifactEntry(ivyUrl, ivyHash) :: entries,
                    poms
                  )
                }
            }
          case Some(pomPath) =>
            val pomUrl = {
              val direct = url.replaceFirst("\\.jar$", ".pom")
              if (
                cachePathForUrlIn(root, direct).toString == pomPath.toString ||
                cachePathForUrl(direct).toString == pomPath.toString
              ) direct
              else
                urlForCachePathIn(root, pomPath)
                  .orElse(urlForCachePathIn(cachePath, pomPath))
                  .getOrElse(urlForCachePath(pomPath))
            }
            sha256Base64(pomPath).flatMap { pomHash =>
              for {
                repoBase <- repoBaseForPom(pomPath, pomUrl)
                parentEntries <- collectParentPoms(pomPath, repoBase, root)
                bomEntries <- collectImportedBoms(
                  pomPath,
                  repoBase,
                  root = root
                )
              } yield {
                val newEntries =
                  jarEntry :: ArtifactEntry(
                    pomUrl,
                    pomHash
                  ) :: parentEntries ++ bomEntries ++ entries
                (newEntries, (pomPath, pomUrl) :: poms)
              }
            }
        }
      }
    }

  for {
    (entries, pomPaths) <- resolved
    resolvedUrls = entries.map(_.url).toSet
    declaredPoms <- collectDeclaredPoms(pomPaths, resolvedUrls, root)
  } yield {
    val declared =
      if (keepDeclaredJars) declaredPoms
      else declaredPoms.filterNot(isJarUrl)
    mergeWinnersAndDeclared(entries, declared)
  }
}

def collectEntries(
    artifacts: List[(Artifact, File)]
)(using HashCache, Repos): IO[List[ArtifactEntry]] =
  collectEntriesFromFiles(
    artifacts.map { (artifact, file) =>
      (artifact.getUrl, Path.fromNioPath(file.toPath))
    }
  )

def isJarUrl(e: ArtifactEntry): Boolean = e.url.endsWith(".jar")

/** The `…/<groupPath>/<artifact>` portion of a Maven URL — i.e. the URL with
  * its `/<version>/<file>` suffix stripped. Two URLs share this prefix iff
  * they're the same (group, artifact) coordinate.
  */
def groupArtifactPath(e: ArtifactEntry): String =
  e.url.replaceFirst("/[^/]+/[^/]+$", "")

/** Combine winners (from the resolved transitive fetch) with the
  * declared-evicted POM/JAR set, dropping any declared JAR whose (group,
  * artifact) is already represented by a winner. Extra JARs for the same
  * coordinate would otherwise shadow the winner's classes on the runtime
  * classpath (different versions => NoSuchMethodError). POMs of evicted
  * versions are kept — scala-cli's offline resolver still walks them.
  */
def mergeWinnersAndDeclared(
    winners: List[ArtifactEntry],
    declared: List[ArtifactEntry]
): List[ArtifactEntry] = {
  val winnerGroupArtifacts =
    winners.filter(isJarUrl).map(groupArtifactPath).toSet
  val filteredDeclared = declared.filterNot { e =>
    isJarUrl(e) && winnerGroupArtifacts.contains(groupArtifactPath(e))
  }
  (winners ++ filteredDeclared).distinctBy(_.url).sortBy(_.url)
}

// --- scala-cli helpers ---

// When launched via the Nix-wrapped `scala-cli-nix`, the wrapper sets
// SCALA_CLI_NIX_SCALA_CLI to an absolute path of the bundled scala-cli build.
// Outside that wrapper (e.g. running the CLI directly during development),
// fall back to whatever `scala-cli` is on PATH.
val resolveScalaCli: IO[String] =
  IO(sys.env.getOrElse("SCALA_CLI_NIX_SCALA_CLI", "scala-cli"))

// --- Target discovery ---

/** A cross-build target: one (platform, scalaVersion) combination. */
case class Target(platform: String, scalaVersion: Option[String]) {

  /** Platform name for the --platform flag (jvm -> jvm, native -> scala-native,
    * js -> scala-js).
    */
  def platformFlag: String = platform match {
    case "native" => "scala-native"
    case "js"     => "scala-js"
    case other    => other
  }

  /** Platform name stored in the lockfile (jvm -> JVM, native -> Native, js ->
    * JS).
    */
  def platformLock: String = platform match {
    case "native" => "Native"
    case "js"     => "JS"
    case _        => "JVM"
  }
}

/** One entry in the JSON output of `scala-cli --power list-targets`. */
case class ListTargetEntry(platform: String, scalaVersion: Option[String])
    derives Decoder

/** Ask scala-cli for the full build matrix. The CLI emits one entry per
  * declared (platform, scalaVersion) combination, so we don't have to parse
  * `using` directives ourselves.
  */
def listTargets(scalaCli: String, inputArgs: List[String]): IO[List[Target]] =
  exec(scalaCli, ("--power" :: "list-targets" :: inputArgs)*)
    .flatMap { json =>
      IO.fromEither(
        parseJson(json)
          .flatMap(_.as[List[ListTargetEntry]])
          .leftMap(e =>
            new RuntimeException(
              s"Failed to parse list-targets JSON: ${e.getMessage}"
            )
          )
      )
    }
    .map(_.map { e =>
      val platform = e.platform match {
        case "Native" => "native"
        case "JS"     => "js"
        case _        => "jvm"
      }
      Target(platform, e.scalaVersion)
    })

/** Compute the lock key for a target given the full target list. */
def targetKey(target: Target, allTargets: List[Target]): String = {
  val multiPlatform = allTargets.map(_.platform).distinct.sizeIs > 1
  val multiVersion = allTargets.map(_.scalaVersion).distinct.sizeIs > 1
  (multiPlatform, multiVersion) match {
    case (true, true) =>
      s"${target.platform}-${target.scalaVersion.getOrElse("default")}"
    case (true, false)  => target.platform
    case (false, true)  => target.scalaVersion.getOrElse("default")
    case (false, false) => target.platform
  }
}

// --- Option case classes ---

case class LockOptions(
    @HelpMessage(
      "Source directory to lock. When set, scala-cli reads sources from <src> and the lockfile records source paths relative to <src>. The lockfile is still written to the current working directory. Useful for locking projects whose sources live outside the lockfile's directory (e.g. a Nix store path)."
    )
    src: Option[String] = None
)
case class InitOptions(
    ref: Option[String] = None,
    @HelpMessage(
      "sbt builds only: extra Maven repository URL to add to Coursier resolution (e.g. an Artifactory virtual repo), as in `lock-sbt`. Repeatable. scala-cli projects declare theirs with `//> using repository` instead."
    )
    repository: List[String] = Nil,
    @HelpMessage(
      "sbt builds only: do not include Maven Central (or ivy2Local) in the Coursier resolution, as in `lock-sbt`. All artifacts must be reachable from the --repository URLs."
    )
    noDefaultRepositories: Boolean = false
)

case class LockCoordsOptions(
    @HelpMessage(
      "Coursier coordinate (org:name:version or org::name::version). Repeatable."
    )
    dep: List[String] = Nil,
    @HelpMessage(
      "Also search the contrib channel (io.get-coursier:apps-contrib) when looking up the positional app name. Mirrors `cs install --contrib`."
    )
    contrib: Boolean = false,
    @HelpMessage(
      "Additional channel as a Maven coord (org:name) of the channel artifact. App descriptors are read from `<name>/resources/<app>.json` inside the channel JAR. Repeatable; searched after the default (and contrib, if enabled) channels."
    )
    channel: List[String] = Nil,
    @HelpMessage(
      "Extra Maven repository URL to add to Coursier resolution (e.g. an Artifactory virtual repo). Repeatable. Credentials are loaded from ~/.config/coursier/credentials.properties (or COURSIER_CREDENTIALS / COURSIER_CONFIG_DIR)."
    )
    repository: List[String] = Nil,
    @HelpMessage(
      "Do not include Maven Central (or ivy2Local) in the Coursier resolution. All artifacts must be reachable from the --repository URLs. Useful when everything is mirrored in a private Artifactory/Nexus instance and Maven Central should not be contacted."
    )
    noDefaultRepositories: Boolean = false,
    @HelpMessage(
      "Main class for raw --dep mode. Optional: if omitted, auto-discovered from the Main-Class attribute in the --dep JARs' META-INF/MANIFEST.MF."
    )
    mainClass: Option[String] = None,
    @HelpMessage(
      "Scala version used to expand `::` / `:::` coordinates (descriptors and --dep). Default: 3.3.0. Set to 2.13.12 for apps published only for 2.13 (e.g. smithy4s)."
    )
    scalaBinary: String = "3.3.0",
    @HelpMessage("Output lockfile path (default: scala.lock.json).")
    @Name("o")
    output: Option[String] = None
)

case class LockSbtOptions(
    @HelpMessage(
      "Extra Maven repository URL to add to Coursier resolution (e.g. an Artifactory virtual repo). Repeatable. Credentials are loaded from ~/.config/coursier/credentials.properties (or COURSIER_CREDENTIALS / COURSIER_CONFIG_DIR)."
    )
    repository: List[String] = Nil,
    @HelpMessage(
      "Do not include Maven Central (or ivy2Local) in the Coursier resolution. All artifacts must be reachable from the --repository URLs."
    )
    noDefaultRepositories: Boolean = false,
    @HelpMessage(
      "An sbt key holding a Seq[ModuleID] that a plugin resolves at task time, outside the modules' `update` (e.g. 'Compile / smithy4sAllExternalDependencies'). Written as in build.sbt, without a project: it is read in every project that defines it, and its resolved artifacts are locked under `extraDependencies`. Repeatable. When omitted, the keys recorded in the existing lockfile are scanned again."
    )
    scanKey: List[String] = Nil,
    @HelpMessage(
      "Clear any scanKeys persisted in the existing lockfile instead of carrying them forward."
    )
    clearScanKeys: Boolean = false,
    @HelpMessage("Output lockfile path (default: scala.lock.json).")
    @Name("o")
    output: Option[String] = None
)
case class DedupCacheOptions(
    @HelpMessage("Apply changes without asking for confirmation.")
    @Name("y")
    yes: Boolean = false,
    @HelpMessage(
      "Create GC roots in /nix/var/nix/gcroots/per-user/<user>/scala-cli-nix-dedup/ to protect the linked store paths from Nix garbage collection. Without this flag, symlinks may dangle after `nix store gc` if the store paths are no longer referenced by any profile."
    )
    gcRoots: Boolean = false
)

// --- Lock command ---

val hashPrinter: Printer = Printer.noSpaces.copy(sortKeys = true)
val lockfilePrinter: Printer =
  Printer.spaces2.copy(sortKeys = true, colonLeft = "", dropNullValues = true)

/** Compute lockfile content without writing it. Always recomputes from scratch.
  */
def computeLock(inputs: List[String], sourceRoot: Option[Path])(using
    HashCache
): IO[String] = {
  // When `--src` is set, relative positional args (e.g. specific files to lock)
  // are resolved under the source root rather than cwd, so that
  // `scn lock --src /nix/store/xxx foo.scala` locks `xxx/foo.scala`. With no
  // positionals, the source root itself is the input. Without `--src`, behavior
  // is unchanged: positionals stay verbatim, or default to ".".
  val inputArgs = sourceRoot match {
    case Some(root) if inputs.isEmpty => List(root.toString)
    case Some(root)                   =>
      inputs.map { i =>
        val p = Path(i)
        if (p.isAbsolute) i else (root / p).toString
      }
    case None => if (inputs.nonEmpty) inputs else List(".")
  }

  for {
    scalaCli <- resolveScalaCli
    cwd <- Files[IO].currentWorkingDirectory
    basePath = sourceRoot.getOrElse(cwd)

    targets <- listTargets(scalaCli, inputArgs)

    _ <- info(
      s"Targets: ${C.bold}${targets.map(t => targetKey(t, targets)).mkString(", ")}${C.reset}"
    )

    // Top-level sources/resourceDirs are the UNION across every target's
    // export. A cross project can scope a source to one platform with a
    // `//> using target.platform <jvm|scala-native>` directive, so each
    // target's export lists a different set of files. Reading only one
    // target's export would silently drop the others' platform-scoped
    // sources and break those targets' Nix builds (the sandbox filters the
    // source tree by this list). Listing every target's sources here is safe:
    // the directive — not the filename — gates which files each platform
    // compiles, so a file scoped to another platform is simply ignored.
    _ <- step("Discovering sources...")
    perTargetScopes <- targets.traverse { target =>
      val versionArgs =
        target.scalaVersion.toList.flatMap(v => List("--scala-version", v))
      for {
        exportJson <- exec(
          scalaCli,
          ("--power" :: "export" :: "--json" :: "--server=false" ::
            "--platform" :: target.platformFlag :: versionArgs ++ inputArgs)*
        )
        export_ <- IO.fromEither(
          parseJson(exportJson)
            .flatMap(_.as[ExportInfo])
            .leftMap(e =>
              new RuntimeException(
                s"Failed to parse export JSON: ${e.getMessage}"
              )
            )
        )
      } yield export_.scopes
        .getOrElse("main", ExportScope(Nil, Nil, Nil, Nil, Nil))
    }
    sources = perTargetScopes
      .flatMap(_.sources.map(stripBase(basePath)))
      .distinct
    resourceDirs = perTargetScopes
      .flatMap(_.resourceDirs.map(stripBase(basePath)))
      .distinct

    targetLocks <- targets.traverse { target =>
      val key = targetKey(target, targets)
      computeTargetLock(scalaCli, inputArgs, basePath, target, key).map(
        key -> _
      )
    }

    lockFile = LockFile(
      version = 9,
      sources = sources,
      resourceDirs = resourceDirs,
      targets = targetLocks.toMap
    )
  } yield lockfilePrinter.print(lockFile.asJson) + "\n"
}

private def computeTargetLock(
    scalaCli: String,
    inputArgs: List[String],
    basePath: Path,
    target: Target,
    key: String
)(using HashCache): IO[TargetLock] = {
  val versionArgs =
    target.scalaVersion.toList.flatMap(v => List("--scala-version", v))
  val exportArgs =
    "--power" :: "export" :: "--json" :: "--server=false" ::
      "--platform" :: target.platformFlag :: versionArgs ++ inputArgs

  for {
    _ <- step(s"Exporting target ${C.bold}$key${C.reset}...")
    exportJson <- exec(scalaCli, exportArgs*)
    rawJson <- IO.fromEither(
      parseJson(exportJson).leftMap(e =>
        new RuntimeException(s"Failed to parse export JSON: ${e.message}")
      )
    )
    exportHash = sha1Hex(hashPrinter.print(rawJson) + "\n")
    export_ <- IO.fromEither(
      rawJson
        .as[ExportInfo]
        .leftMap(e =>
          new RuntimeException(s"Failed to decode export JSON: ${e.message}")
        )
    )
    result <- computeTargetLockContent(
      scalaCli,
      inputArgs,
      basePath,
      target,
      key,
      export_,
      exportHash
    )
  } yield result
}

private def stripBase(base: Path)(s: String): String =
  s.stripPrefix(base.toString + "/")
    .stripPrefix("/private" + base.toString + "/")

private def computeTargetLockContent(
    scalaCli: String,
    inputArgs: List[String],
    basePath: Path,
    target: Target,
    key: String,
    export_ : ExportInfo,
    exportHash: String
)(using HashCache): IO[TargetLock] = {
  val scalaVersion = export_.scalaVersion
  val scalaMajor = scalaVersion.takeWhile(_ != '.')
  val mainScope =
    export_.scopes.getOrElse("main", ExportScope(Nil, Nil, Nil, Nil, Nil))
  val testScope = export_.scopes.get("test")
  val deps = mainScope.dependencies.map { d =>
    s"${d.groupId}:${d.artifactId.fullName}:${d.version}"
  }
  // scala-cli reports the active resolver URLs (including ones added via
  // `//> using repository <url>`). We feed the non-default Maven repos into
  // every Coursier `Fetch` for this target so transitive resolution can find
  // artifacts that only live in private/Artifactory repos.
  val nonDefaultRepoUrls = extraRepoUrlsFromResolvers(mainScope.resolvers)
  given Repos = Repos(nonDefaultRepoUrls)

  scalaMajor match {
    case "3" | "2" =>
      // The standard library is platform-suffixed: scala-cli resolves
      // `scala3-library_sjs1_3` for Scala.js (and the JVM `scala3-library_3`
      // for JVM/Native — Native's own `scala3lib_native` arrives via
      // `injectedDependencies`). The JS suffix isn't reported in the export's
      // injectedDependencies, so we add it here as a direct dep; otherwise
      // `scala-cli package --offline` can't find `scala3-library_sjs1_3` in the
      // cache. The compiler always runs on the JVM, so `scala3-compiler_3` is
      // correct for every platform.
      val isJs = target.platform == "js"
      val (compilerArtifact, libraryArtifact) = scalaMajor match {
        case "3" =>
          val libArtifactId =
            if (isJs) "scala3-library_sjs1_3" else "scala3-library_3"
          (
            Dependency.of("org.scala-lang", "scala3-compiler_3", scalaVersion),
            Dependency.of("org.scala-lang", libArtifactId, scalaVersion)
          )
        case _ =>
          (
            Dependency.of("org.scala-lang", "scala-compiler", scalaVersion),
            Dependency.of("org.scala-lang", "scala-library", scalaVersion)
          )
      }

      def toDeps(eds: List[ExportDependency]): List[Dependency] =
        eds.map(d => Dependency.of(d.groupId, d.artifactId.fullName, d.version))

      // scala-cli builds main and test as two separate `Build` scopes, each
      // with its own Coursier resolution. Per scope, the effective direct-dep
      // set is the user's deps plus scala-cli's own `injectedDependencies`
      // (Native/JS runtime libs + nscplugin for both scopes; JVM test-runner /
      // Native test-interface / JS test-bridge for Test only). Resolving each
      // scope with its full direct-dep set keeps the lockfile's winners
      // aligned with what `scala-cli package --offline` / `test --offline`
      // expects — including cases where a test framework outranks a main-scope
      // dep (e.g. munit 1.3.0 pulling javalib_native 0.5.11 while the main
      // scope pins 0.5.10).
      val mainInjected = toDeps(mainScope.injectedDependencies)
      val testInjected =
        testScope.map(s => toDeps(s.injectedDependencies)).getOrElse(Nil)

      for {
        _ <- info(s"Scala version: ${C.bold}$scalaVersion${C.reset}")
        _ <- info(s"Platform: ${C.bold}${target.platformLock}${C.reset}")
        _ <- info(s"Found ${C.bold}${deps.size}${C.reset} dependencies")
        _ <- nonDefaultRepoUrls.traverse_(url =>
          info(s"Extra repository: ${C.bold}$url${C.reset}")
        )

        _ <- step("Fetching compiler dependencies...")
        compilerArtifacts <- fetchArtifacts(compilerArtifact)
        _ <- info(
          s"Compiler: ${C.bold}${compilerArtifacts.size}${C.reset} artifacts"
        )

        _ <- step("Fetching library dependencies...")
        userDeps = deps.map { dep =>
          val parts = dep.split(":")
          Dependency.of(parts(0), parts(1), parts(2))
        }
        allLibDeps = (libraryArtifact +: userDeps) ++ mainInjected
        libArtifacts <- fetchArtifacts(allLibDeps*)
        _ <- info(
          s"Libraries: ${C.bold}${libArtifacts.size}${C.reset} artifacts (transitive)"
        )

        nativeLockDeps <- export_.nativeOptions.traverse { opts =>
          for {
            _ <- step("Fetching native tooling dependencies...")
            toolingArtifacts <- fetchArtifacts(
              toDeps(opts.toolingDependencies)*
            )
            _ <- info(
              s"Native tooling: ${C.bold}${toolingArtifacts.size}${C.reset} artifacts"
            )
            toolingEntries <- collectEntries(toolingArtifacts)
          } yield NativeLockDeps(
            scalaNativeVersion = opts.scalaNativeVersion,
            toolingDependencies = toolingEntries
          )
        }

        jsLockDeps <- export_.jsOptions.traverse { opts =>
          // The Scala.js linker is `scalajscli_2.13:<cliVer>+` with
          // `scalajs-linker_2.13` forced to the project's Scala.js version —
          // identical to scala-cli's `ScalaJsLinker.linkerCommand`. We resolve
          // it as plain JARs so the build can run it on the JVM offline.
          val toolingDeps = toDeps(opts.toolingDependencies)
          val forced =
            List(("org.scala-js", "scalajs-linker_2.13", opts.scalaJsVersion))
          for {
            _ <- step("Fetching Scala.js linker dependencies...")
            toolingArtifacts <- fetchArtifactsForced(forced, toolingDeps*)
            _ <- info(
              s"Scala.js linker: ${C.bold}${toolingArtifacts.size}${C.reset} artifacts"
            )
            toolingEntries <- collectEntries(toolingArtifacts)
          } yield JsLockDeps(
            scalaJsVersion = opts.scalaJsVersion,
            scalaJsCliVersion = opts.scalaJsCliVersion,
            toolingDependencies = toolingEntries
          )
        }

        // Test scope: scala-cli runs a separate Coursier resolution that
        // combines user-declared test deps with scope-specific injections (JVM
        // test-runner, Native test-interface, JS test-bridge, plus the
        // platform runtime libs that also appear in the main scope). The
        // injections come from `tScope.injectedDependencies` when scala-cli
        // populates that field; otherwise `injectedFor` reconstructs them.
        testLock <- testScope
          .filter(s =>
            s.sources.nonEmpty || s.dependencies != mainScope.dependencies
          )
          .traverse { tScope =>
            val testDeps = tScope.dependencies.map(d =>
              Dependency.of(d.groupId, d.artifactId.fullName, d.version)
            )
            val allTestDeps = (libraryArtifact +: testDeps) ++ testInjected
            for {
              _ <- step("Fetching test dependencies...")
              testArtifacts <- fetchArtifacts(allTestDeps*)
              _ <- info(
                s"Test: ${C.bold}${testArtifacts.size}${C.reset} artifacts (transitive)"
              )
              testEntries <- collectEntries(testArtifacts)
            } yield TestLock(
              sources = tScope.sources.map(stripBase(basePath)),
              resourceDirs = tScope.resourceDirs.map(stripBase(basePath)),
              libraryDependencies = testEntries
            )
          }

        _ <- step("Hashing artifacts...")
        compilerEntries <- collectEntries(compilerArtifacts)
        libEntries <- collectEntries(libArtifacts)
      } yield TargetLock(
        scalaVersion = scalaVersion,
        platform = target.platformLock,
        exportHash = exportHash,
        compiler = compilerEntries,
        libraryDependencies = libEntries,
        native = nativeLockDeps,
        js = jsLockDeps,
        test = testLock
      )

    case _ =>
      error(
        s"Unsupported Scala major version: $scalaMajor (from $scalaVersion)"
      ) *>
        IO.raiseError(
          new RuntimeException(
            s"Unsupported Scala major version: $scalaMajor (from $scalaVersion)"
          )
        )
  }
}

/** Load the persistent hash cache, run `body` with it in scope, and save the
  * cache on the way out (even on failure, so partial progress isn't lost).
  */
def withHashCache[A](body: HashCache ?=> IO[A]): IO[A] =
  for {
    location <- HashCache.defaultLocation
    cache <- HashCache.load(location)
    result <- body(using cache).guarantee {
      cache.currentStats.flatMap { s =>
        info(
          s"Hash cache: ${C.bold}${s.hits}${C.reset} hits, ${C.bold}${s.misses}${C.reset} misses ${C.dim}(${cache.location})${C.reset}"
        )
      } *> cache.save
    }
  } yield result

def lock(inputs: List[String], sourceRoot: Option[String]): IO[ExitCode] =
  withHashCache {
    for {
      resolvedRoot <- sourceRoot.traverse(absolutePath)
      content <- computeLock(inputs, resolvedRoot)
      cwd <- Files[IO].currentWorkingDirectory
      lockfilePath = cwd / "scala.lock.json"
      existingContent <- Files[IO]
        .exists(lockfilePath)
        .ifM(readFile(lockfilePath), IO.pure(""))
      _ <-
        if (existingContent == content)
          info("Lock is up to date.")
        else
          step("Writing lockfile...") *>
            writeFile(lockfilePath, content) *>
            success(s"Wrote ${C.bold}scala.lock.json${C.reset}")
    } yield ExitCode.Success
  }

// --- Init command ---

private val ShaPattern = "^[0-9a-f]{40}$".r

private def pinSuffix(value: String): String =
  if (ShaPattern.matches(value)) s"?rev=$value"
  else s"?ref=$value"

def resolveScalaCliNixUrl(ref: Option[String]): IO[String] = {
  val baseUrl = "github:scala-nix/scala-cli-nix"
  ref match {
    case None                         => IO.pure(baseUrl)
    case Some(value) if value.isEmpty => IO.pure(baseUrl)
    case Some(value)                  => IO.pure(s"$baseUrl${pinSuffix(value)}")
  }
}

def init(
    inputs: List[String],
    opts: InitOptions
)(using Client[IO]): IO[ExitCode] = {
  val ref = opts.ref
  // `--repository` / `--no-default-repositories` only reach the sbt path:
  // scala-cli projects declare repositories in their sources, which `lock`
  // picks up from `export --json`.
  val repos = Repos(opts.repository.distinct, opts.noDefaultRepositories)
  val warnUnusedRepos: IO[Unit] =
    warn(
      "--repository / --no-default-repositories only apply to sbt builds; ignoring them. " +
        "scala-cli projects declare repositories with `//> using repository`."
    ).whenA(opts.repository.nonEmpty || opts.noDefaultRepositories)
  for {
    cwd <- Files[IO].currentWorkingDirectory
    lockPath = cwd / "scala.lock.json"
    lockExists <- Files[IO].exists(lockPath)
    // Only a bare `init` picks the sbt path: positional inputs are scala-cli
    // sources or a GitHub URL, whatever else sits in the directory.
    isSbt <-
      if (inputs.isEmpty) Files[IO].exists(cwd / "build.sbt")
      else IO.pure(false)
    result <-
      if (lockExists)
        readFile(lockPath).flatMap { existing =>
          lockfileKind(existing) match {
            case Some("sbt") =>
              info(
                s"${C.bold}scala.lock.json${C.reset} already exists, running ${C.bold}lock-sbt${C.reset} instead."
              ) *> lockSbt(
                LockSbtOptions(
                  repository = opts.repository,
                  noDefaultRepositories = opts.noDefaultRepositories
                )
              )
            case _ =>
              warnUnusedRepos *> info(
                s"${C.bold}scala.lock.json${C.reset} already exists, running ${C.bold}lock${C.reset} instead."
              ) *> lock(inputs, sourceRoot = None)
          }
        }
      else
        inputs match {
          case singleUrl :: Nil if looksLikeGitHubUrl(singleUrl) =>
            IO.fromEither(
              parseGitHubUrl(singleUrl)
                .leftMap(msg => new RuntimeException(msg))
            ).flatMap(repo =>
              warnUnusedRepos *> doInitFromGitHub(cwd, repo, ref)
            )
          case _ if inputs.nonEmpty =>
            warnUnusedRepos *> doInit(cwd, inputs, ref)
          case _ if isSbt =>
            doInitSbt(cwd, ref, repos)
          case _ =>
            Files[IO]
              .list(cwd)
              .filter(_.extName == ".scala")
              .compile
              .toList
              .flatMap { scalaFiles =>
                if (scalaFiles.isEmpty)
                  error(
                    "No .scala files or build.sbt found in current directory."
                  ).as(ExitCode.Error)
                else
                  warnUnusedRepos *> doInit(cwd, inputs, ref)
              }
        }
  } yield result
}

private def looksLikeGitHubUrl(s: String): Boolean = {
  val lower = s.toLowerCase
  lower.startsWith("https://github.com/") || lower.startsWith(
    "http://github.com/"
  )
}

/** The lockfile's top-level `kind`, if it parses. A lockfile without one is a
  * scala-cli lockfile, which the caller treats the same as an unreadable one.
  */
def lockfileKind(content: String): Option[String] =
  parseJson(content).toOption.flatMap(_.hcursor.get[String]("kind").toOption)

/** What a local `init` scaffolds around its lockfile. The two local flavours
  * (scala-cli and sbt) differ only in the derivation they write, whether
  * `callPackage ./derivation.nix` yields one package or an attrset of them, and
  * which build tool the devShell offers.
  */
case class InitScaffold(
    derivation: String,
    buildFn: String,
    returnsAttrset: Boolean,
    devShellTool: String
)

def scalaCliInitScaffold(pname: String, isCross: Boolean): InitScaffold = {
  val buildFn = if (isCross) "buildScalaCliApps" else "buildScalaCliApp"
  InitScaffold(
    derivation = s"""{ scala-cli-nix }:
                    |
                    |scala-cli-nix.$buildFn {
                    |  pname = "$pname";
                    |  version = "0.1.0";
                    |  src = ./.;
                    |  lockFile = ./scala.lock.json;
                    |}
                    |""".stripMargin,
    buildFn = buildFn,
    returnsAttrset = isCross,
    devShellTool = "scala-cli"
  )
}

/** Pick the sbt builder from the build's shape:
  *   - one runnable module → `buildSbtApp`, naming the `module` only when the
  *     lockfile has more than one (sbt's synthesized aggregate root counts, so
  *     a two-project build usually needs it);
  *   - several → `buildSbtApps`, an attrset keyed by project id.
  *
  * A build with no main class anywhere is a library, which the sbt builders
  * can't package as an app; that's a `Left` with the fix.
  */
def sbtInitScaffold(
    pname: String,
    moduleIds: List[String],
    runnable: List[String]
): Either[String, InitScaffold] = {
  def scaffold(buildFn: String, moduleLine: String, attrset: Boolean) =
    InitScaffold(
      derivation = s"""{ scala-cli-nix }:
                      |
                      |scala-cli-nix.$buildFn {
                      |  pname = "$pname";
                      |  version = "0.1.0";
                      |  src = ./.;
                      |$moduleLine  lockFile = ./scala.lock.json;
                      |}
                      |""".stripMargin,
      buildFn = buildFn,
      returnsAttrset = attrset,
      devShellTool = "sbt"
    )
  runnable.sorted match {
    case Nil =>
      Left(
        s"No sbt module has a main class (modules: ${moduleIds.sorted.mkString(", ")}). " +
          """Set `Compile / mainClass := Some("...")` for the app module in build.sbt and run `scn init` again."""
      )
    case only :: Nil if moduleIds.sizeIs > 1 =>
      Right(scaffold("buildSbtApp", s"""  module = "$only";\n""", false))
    case _ :: Nil =>
      Right(scaffold("buildSbtApp", "", false))
    case _ =>
      Right(scaffold("buildSbtApps", "", true))
  }
}

def renderInitFlake(scaffold: InitScaffold, scalaCliNixUrl: String): String = {
  // An attrset from callPackage (cross scala-cli builds, `buildSbtApps`) becomes
  // `packages.${system}` as is, e.g. packages.${system}.jvm — no default
  // package. A single derivation is wrapped as { default = ...; } so
  // `nix build` works without naming it.
  val packagesExpr =
    if (scaffold.returnsAttrset) "pkgs.callPackage ./derivation.nix { }"
    else "{ default = pkgs.callPackage ./derivation.nix { }; }"
  s"""|{
      |  inputs = {
      |    nixpkgs.url = "github:NixOS/nixpkgs";
      |    scala-cli-nix.url = "$scalaCliNixUrl";
      |    scala-cli-nix.inputs.nixpkgs.follows = "nixpkgs";
      |  };
      |
      |  outputs = { self, nixpkgs, scala-cli-nix, ... }:
      |    let
      |      forAllSystems = nixpkgs.lib.genAttrs [ "x86_64-linux" "aarch64-darwin" "x86_64-darwin" ];
      |    in {
      |      packages = forAllSystems (system:
      |        let
      |          pkgs = import nixpkgs {
      |            inherit system;
      |            overlays = [ scala-cli-nix.overlays.default ];
      |          };
      |        in $packagesExpr
      |      );
      |
      |      # Pull `passthru.tests` from every package into checks, so
      |      # `nix flake check` runs the test scope of each target.
      |      checks = forAllSystems (system:
      |        let
      |          pkgs = import nixpkgs {
      |            inherit system;
      |            overlays = [ scala-cli-nix.overlays.default ];
      |          };
      |        in pkgs.scala-cli-nix.collectChecks self.packages.$${system}
      |      );
      |
      |      devShells = forAllSystems (system:
      |        let
      |          pkgs = import nixpkgs {
      |            inherit system;
      |            overlays = [ scala-cli-nix.overlays.default ];
      |          };
      |        in {
      |          default = pkgs.mkShell {
      |            buildInputs = [
      |              pkgs.${scaffold.devShellTool}
      |              pkgs.scala-cli-nix-cli
      |            ];
      |          };
      |        }
      |      );
      |    };
      |}
      |""".stripMargin
}

/** Files for `derivation.nix` and `flake.nix`, minus any that already exist. An
  * existing flake gets printed instructions for wiring the package in instead
  * of being overwritten; an existing derivation is left alone.
  */
private def prepareInitFiles(
    cwd: Path,
    scaffold: InitScaffold,
    scalaCliNixUrl: String
): IO[List[(Path, String)]] = {
  val prepareDerivation: IO[List[(Path, String)]] =
    Files[IO].exists(cwd / "derivation.nix").flatMap {
      case true =>
        warn("derivation.nix already exists, skipping.").as(Nil)
      case false =>
        IO.pure(List(cwd / "derivation.nix" -> scaffold.derivation))
    }

  val prepareFlake: IO[List[(Path, String)]] =
    Files[IO].exists(cwd / "flake.nix").flatMap {
      case true =>
        errln("") *>
          warn("flake.nix already exists. Add the following to your flake:") *>
          errln("") *>
          errln(s"  ${C.bold}1.${C.reset} Add the input:") *>
          errln("") *>
          errln(
            s"""    ${C.dim}scala-cli-nix.url = "$scalaCliNixUrl";${C.reset}"""
          ) *>
          errln(
            s"""    ${C.dim}scala-cli-nix.inputs.nixpkgs.follows = "nixpkgs";${C.reset}"""
          ) *>
          errln("") *>
          errln(s"  ${C.bold}2.${C.reset} Apply the overlay to nixpkgs:") *>
          errln("") *>
          errln(s"    ${C.dim}pkgs = import nixpkgs {${C.reset}") *>
          errln(s"    ${C.dim}  inherit system;${C.reset}") *>
          errln(
            s"    ${C.dim}  overlays = [ scala-cli-nix.overlays.default ];${C.reset}"
          ) *>
          errln(s"    ${C.dim}};${C.reset}") *>
          errln("") *>
          errln(s"  ${C.bold}3.${C.reset} Add the package(s):") *>
          errln("") *>
          errln(
            if (scaffold.returnsAttrset)
              s"    ${C.dim}# ${scaffold.buildFn} returns an attrset — flatten into packages:${C.reset}\n" +
                s"    ${C.dim}pkgs.callPackage ./derivation.nix { }${C.reset}"
            else
              s"    ${C.dim}packages.default = pkgs.callPackage ./derivation.nix { };${C.reset}"
          ) *>
          errln("") *>
          errln(
            s"  ${C.bold}4.${C.reset} Expose tests as checks (so ${C.dim}nix flake check${C.reset} runs them):"
          ) *>
          errln("") *>
          errln(
            s"    ${C.dim}checks.$${system} = pkgs.scala-cli-nix.collectChecks self.packages.$${system};${C.reset}"
          ) *>
          errln("") *>
          errln(
            s"  ${C.bold}5.${C.reset} Add to your devShell (provides ${C.dim}scala-cli-nix${C.reset} and the ${C.dim}scn${C.reset} alias):"
          ) *>
          errln("") *>
          errln(s"    ${C.dim}pkgs.${scaffold.devShellTool}${C.reset}") *>
          errln(s"    ${C.dim}pkgs.scala-cli-nix-cli${C.reset}") *>
          errln("").as(Nil)
      case false =>
        IO.pure(
          List(cwd / "flake.nix" -> renderInitFlake(scaffold, scalaCliNixUrl))
        )
    }

  (prepareDerivation, prepareFlake).mapN(_ ++ _)
}

/** Write the scaffolded files and the lockfile, then `git add` them when cwd is
  * in a work tree — an unstaged `flake.nix` is invisible to `nix build`.
  */
private def writeInitFiles(
    cwd: Path,
    scaffoldFiles: List[(Path, String)],
    lockContent: String
): IO[ExitCode] = {
  val pendingFiles = scaffoldFiles :+ ((cwd / "scala.lock.json") -> lockContent)
  val fileNames = pendingFiles.map(_._1.fileName.toString)
  for {
    _ <- step("Writing files...")
    _ <- pendingFiles.traverse_ { case (path, content) =>
      writeFile(path, content)
    }
    _ <- pendingFiles.traverse_ { case (path, _) =>
      success(s"Wrote ${C.bold}${path.fileName}${C.reset}")
    }
    _ <- errln("")
    isGit <- execCode("git", "rev-parse", "--is-inside-work-tree")
    _ <-
      if (isGit == 0)
        step("Staging generated files...") *>
          exec("git", ("add" :: fileNames)*).void *>
          success(s"Staged ${C.bold}${fileNames.mkString(" ")}${C.reset}")
      else
        IO.unit
    _ <- errln(
      s"${C.bold}Done!${C.reset} Run ${C.green}nix build${C.reset} to build your project."
    )
  } yield ExitCode.Success
}

private def initBanner(pname: String): IO[Unit] =
  errln("") *>
    errln(
      s"${C.bold}Initializing scala-cli-nix project: ${C.green}$pname${C.reset}"
    ) *>
    errln("")

private def doInit(
    cwd: Path,
    inputs: List[String],
    ref: Option[String]
): IO[ExitCode] = withHashCache {
  val pname = cwd.fileName.toString
  for {
    _ <- initBanner(pname)
    scalaCli <- resolveScalaCli
    scalaCliNixUrl <- resolveScalaCliNixUrl(ref)
    targets <- listTargets(scalaCli, inputs)
    scaffold = scalaCliInitScaffold(pname, isCross = targets.sizeIs > 1)
    scaffoldFiles <- prepareInitFiles(cwd, scaffold, scalaCliNixUrl)
    _ <- errln("")
    lockContent <- computeLock(inputs, sourceRoot = None)
    code <- writeInitFiles(cwd, scaffoldFiles, lockContent)
  } yield code
}

/** `init` for an sbt build: the `lock-sbt` pipeline, then a derivation shaped
  * after the build's runnable modules. Unlike the scala-cli path, the manifest
  * (which compiles the project) has to run before anything is scaffolded,
  * because only it knows which modules have a main class. `repos` come from
  * `init --repository` / `--no-default-repositories`, as for `lock-sbt`.
  * `--scan-key`s aren't taken here; `scn lock-sbt --scan-key` adds them and
  * rewrites the lockfile in place.
  */
private def doInitSbt(
    cwd: Path,
    ref: Option[String],
    repos: Repos
): IO[ExitCode] =
  withHashCache {
    given Repos = repos
    val pname = cwd.fileName.toString
    for {
      _ <- initBanner(pname)
      scalaCliNixUrl <- resolveScalaCliNixUrl(ref)
      _ <- info(s"Found ${C.bold}build.sbt${C.reset}, locking as an sbt build.")
      _ <- step("Reading the sbt build...")
      manifest <- runSbtManifest(cwd, scanKeys = Nil)
      code <- sbtInitScaffold(
        pname,
        manifest.modules.map(_.id),
        manifest.modules.filter(_.mainClass.isDefined).map(_.id)
      ) match {
        case Left(msg)       => error(msg).as(ExitCode.Error)
        case Right(scaffold) =>
          for {
            lockContent <- computeSbtLock(manifest, scanKeys = Nil)
            _ <- errln("")
            scaffoldFiles <- prepareInitFiles(cwd, scaffold, scalaCliNixUrl)
            code <- writeInitFiles(cwd, scaffoldFiles, lockContent)
          } yield code
      }
    } yield code
  }

/** GitHub-URL flavoured `init`. Resolves the URL to a pinned commit + tarball,
  * writes a fetchFromGitHub-shaped `derivation.nix` next to a freshly-locked
  * `scala.lock.json`. Unlike the local `doInit`, this path doesn't scaffold a
  * `flake.nix` — external builds live inside the host repo's flake, not
  * standalone. We print a hint for Scala-Native projects that may need
  * `attrOverrides`-supplied native libs (libcurl, etc.).
  */
private def doInitFromGitHub(
    cwd: Path,
    repo: GitHubRepo,
    scalaCliNixRef: Option[String]
)(using Client[IO]): IO[ExitCode] = withHashCache {
  for {
    _ <- errln("")
    _ <- step(
      s"Resolving ${C.bold}${repo.owner}/${repo.repo}${C.reset}" +
        repo.ref.fold("")(r => s" @ ${C.bold}$r${C.reset}") + "..."
    )
    resolved <- resolveRev(repo)
    _ <- info(s"Commit: ${C.bold}${resolved.rev}${C.reset}")

    _ <- step("Computing version...")
    version <- computeVersion(resolved)
    _ <- info(s"Version: ${C.bold}$version${C.reset}")

    fetched <- prefetchTarball(resolved)
    _ <- info(s"Source: ${C.dim}${fetched.storePath}${C.reset}")

    derivationPath = cwd / "derivation.nix"
    lockPath = cwd / "scala.lock.json"

    derivationExists <- Files[IO].exists(derivationPath)
    _ <-
      if (derivationExists)
        warn(s"${C.bold}derivation.nix${C.reset} already exists, skipping.")
      else IO.unit

    // scala-cli refuses to evaluate `//> using computeVersion git:dynver`
    // when there's no .git (it materializes the source into its virtual-projects
    // cache, which is .git-less). GitHub tarballs never have one. We copy the
    // tarball to a writable dir, strip the directive, and lock against the copy.
    // The generated derivation embeds a matching `runCommand` wrapper so the
    // build step does the same.
    sanitizedSrc <- sanitizeSrcForDynver(fetched.storePath)
    needsDynverPatch = sanitizedSrc != fetched.storePath

    _ <- step("Locking dependencies...")
    lockContent <- computeLock(Nil, sourceRoot = Some(sanitizedSrc))
    isNative = lockContent.contains("\"platform\": \"Native\"")

    derivationContent = renderGitHubDerivation(
      pname = repo.repo,
      version = version,
      resolved = resolved,
      sha256Sri = fetched.sha256Sri,
      needsDynverPatch = needsDynverPatch
    )

    _ <-
      if (derivationExists) IO.unit
      else writeFile(derivationPath, derivationContent)
    _ <- writeFile(lockPath, lockContent)

    _ <- errln("")
    _ <- success(
      s"Wrote ${C.bold}derivation.nix${C.reset} and ${C.bold}scala.lock.json${C.reset}."
    )
    _ <-
      if (isNative) errln("") *> printNativeHint()
      else IO.unit
  } yield ExitCode.Success
}

/** Render the external-build `derivation.nix`. Single-target shape: the
  * `target =` arg of `buildScalaCliApp` is omitted because we expect one target
  * per external build (multi-target projects can switch to `buildScalaCliApps`,
  * but that's a manual edit and rare for upstreams that don't already package
  * themselves).
  */
def renderGitHubDerivation(
    pname: String,
    version: String,
    resolved: ResolvedRepo,
    sha256Sri: String,
    needsDynverPatch: Boolean
): String = {
  val args =
    if (needsDynverPatch) "{ scala-cli-nix, fetchFromGitHub, runCommand }"
    else "{ scala-cli-nix, fetchFromGitHub }"

  val fetchSection =
    s"""  src = fetchFromGitHub {
       |    owner = "${resolved.owner}";
       |    repo = "${resolved.repo}";
       |    rev = "${resolved.rev}";
       |    hash = "$sha256Sri";
       |  };""".stripMargin

  val srcSection =
    if (!needsDynverPatch)
      fetchSection
    else
      s"""  # The upstream `project.scala` declares `//> using computeVersion git:dynver`,
         |  # which scala-cli refuses to evaluate without a real .git directory. Strip
         |  # it so the build matches what `scn init` saw at lock time (BuildInfo falls
         |  # back to `projectVersion = None`).
         |  src =
         |    let
         |      raw = fetchFromGitHub {
         |        owner = "${resolved.owner}";
         |        repo = "${resolved.repo}";
         |        rev = "${resolved.rev}";
         |        hash = "$sha256Sri";
         |      };
         |    in runCommand "${resolved.repo}-src-${resolved.shortRev}" { } ''
         |      cp -r $${raw} $$out
         |      chmod -R u+w $$out
         |      find $$out -name '*.scala' -exec sed -i '/^\\/\\/> using computeVersion git:dynver$$/d' {} +
         |    '';""".stripMargin

  s"""$args:
     |
     |scala-cli-nix.buildScalaCliApp {
     |  pname = "$pname";
     |  version = "$version";
     |$srcSection
     |  lockFile = ./scala.lock.json;
     |}
     |""".stripMargin
}

/** Check whether any .scala file at `src` carries
  * `//> using computeVersion git:dynver`, and if so produce a writable copy
  * with the directive stripped. Returns the original path unchanged when no
  * patch is needed.
  *
  * We use `find -exec grep -l ...` to detect, then `cp -r` + `sed -i` to patch.
  * The temp dir is created under `$TMPDIR`; we leave it on disk because the
  * caller may still be reading from it (lock writes its results before
  * returning) — the OS cleans up on reboot.
  */
def sanitizeSrcForDynver(src: Path): IO[Path] = {
  val dynverPattern = "//> using computeVersion git:dynver"
  for {
    hits <- exec(
      "sh",
      "-c",
      s"""find ${shellEscape(
          src.toString
        )} -name '*.scala' -exec grep -l -F ${shellEscape(
          dynverPattern
        )} {} + || true"""
    )
    needsPatch = hits.trim.nonEmpty
    result <-
      if (!needsPatch) IO.pure(src)
      else {
        for {
          _ <- info(
            s"Source uses ${C.dim}git:dynver${C.reset}; patching for lock + build."
          )
          tmp <- exec("mktemp", "-d", "-t", "scn-init-XXXXXX").map(_.trim)
          dest = Path(tmp) / "src"
          _ <- exec("cp", "-r", src.toString, dest.toString)
          _ <- exec("chmod", "-R", "u+w", dest.toString)
          _ <- exec(
            "sh",
            "-c",
            s"""find ${shellEscape(
                dest.toString
              )} -name '*.scala' -exec sed -i.bak '/^\\/\\/> using computeVersion git:dynver$$/d' {} + && find ${shellEscape(
                dest.toString
              )} -name '*.bak' -delete"""
          )
        } yield dest
      }
  } yield result
}

private def shellEscape(s: String): String =
  "'" + s.replace("'", "'\\''") + "'"

private def printNativeHint(): IO[Unit] =
  errln(
    s"""${C.bold}Hint:${C.reset} this is a Scala Native project. If `nix build` fails with a
       |linker error, the binary likely needs extra native libs at link time
       |(e.g. libcurl for sttp's CurlBackend, libidn2 on Linux). Pass them via
       |`attrOverrides`:
       |
       |  ${C.dim}{ scala-cli-nix, fetchFromGitHub, lib, stdenv, curl, libidn2 }:${C.reset}
       |
       |  ${C.dim}scala-cli-nix.buildScalaCliApp {${C.reset}
       |  ${C.dim}  ...${C.reset}
       |  ${C.dim}  attrOverrides = attrs: _platform: attrs // {${C.reset}
       |  ${C.dim}    buildInputs = (attrs.buildInputs or [])${C.reset}
       |  ${C.dim}      ++ [ curl ]${C.reset}
       |  ${C.dim}      ++ lib.optional stdenv.isLinux libidn2;${C.reset}
       |  ${C.dim}  };${C.reset}
       |  ${C.dim}}${C.reset}""".stripMargin
  )

// --- GitHub URL handling (for `init <url>`) ---

/** A GitHub repo reference parsed from a browser URL:
  *   - `https://github.com/<owner>/<repo>` → ref = None
  *   - `https://github.com/<owner>/<repo>/tree/<ref>` → ref = Some(<ref>)
  * `<ref>` is anything: a branch, a tag, a commit sha. We resolve it to a
  * concrete sha later (see `resolveRev`).
  */
case class GitHubRepo(owner: String, repo: String, ref: Option[String])

case class ResolvedRepo(owner: String, repo: String, rev: String) {
  def shortRev: String = rev.take(7)
  def archiveUrl: String =
    s"https://github.com/$owner/$repo/archive/$rev.tar.gz"
}

case class FetchedRepo(
    resolved: ResolvedRepo,
    sha256Sri: String,
    storePath: Path
)

/** Parse a GitHub web URL into owner/repo/ref. Trailing `.git` is tolerated;
  * anything past `/tree/<ref>` (e.g. `/tree/main/path/inside`) is rejected
  * because we don't have a notion of subdirectory roots yet.
  */
def parseGitHubUrl(url: String): Either[String, GitHubRepo] = {
  val trimmed = url.trim.stripSuffix("/")
  val stripped = trimmed
    .stripPrefix("https://")
    .stripPrefix("http://")

  if (!stripped.startsWith("github.com/"))
    Left(s"Not a github.com URL: $url")
  else {
    val parts = stripped.stripPrefix("github.com/").split('/').toList
    parts match {
      case owner :: rawRepo :: Nil =>
        Right(GitHubRepo(owner, rawRepo.stripSuffix(".git"), None))
      case owner :: rawRepo :: "tree" :: ref :: Nil =>
        Right(GitHubRepo(owner, rawRepo.stripSuffix(".git"), Some(ref)))
      case owner :: rawRepo :: "tree" :: _ =>
        Left(
          s"Subdirectory refs (`/tree/<ref>/<path>`) are not supported: $url"
        )
      case _ =>
        Left(s"Unrecognised github.com URL shape: $url")
    }
  }
}

private val Sha1HexPattern = "^[0-9a-f]{40}$".r

/** GitHub API base — kept here so test code can override (and so we touch one
  * place if we ever proxy through a fork).
  */
private val GitHubApiBase: Uri =
  Uri.unsafeFromString("https://api.github.com")

/** Issue a GET against the GitHub REST API and return the response body, or
  * fail with an HTTP-coded error. `Accept: application/vnd.github+json` is
  * standard for v3 endpoints; no auth is sent — unauthenticated requests are
  * fine for public repos at the rate we run them (one or two per `init`).
  */
private def githubApiGet(
    path: String
)(using client: Client[IO]): IO[String] = {
  val uri = GitHubApiBase.withPath(Uri.Path.unsafeFromString(path))
  val req = Request[IO](uri = uri).putHeaders(
    org.http4s.headers.Accept(
      org.http4s.MediaType.unsafeParse("application/vnd.github+json")
    ),
    org.http4s.headers.`User-Agent`(
      org.http4s.ProductId("scala-cli-nix", Some("0.1"))
    )
  )
  client.run(req).use { resp =>
    resp.bodyText.compile.string.flatMap { body =>
      resp.status match {
        case Status.Ok => IO.pure(body)
        case sc        =>
          IO.raiseError(
            new RuntimeException(
              s"GitHub API GET $path failed: HTTP ${sc.code} ${sc.reason}\n$body"
            )
          )
      }
    }
  }
}

/** Resolve a ref to a commit sha. If `ref` is already a 40-char hex sha, skip
  * the API call. Otherwise GET /repos/:owner/:repo/commits/:ref — GitHub
  * returns the resolved commit (and follows branches & tags). When `ref` is
  * None we resolve the repo's default branch via the repo metadata.
  */
def resolveRev(
    repo: GitHubRepo
)(using Client[IO]): IO[ResolvedRepo] =
  repo.ref match {
    case Some(r) if Sha1HexPattern.matches(r) =>
      IO.pure(ResolvedRepo(repo.owner, repo.repo, r))
    case refOpt =>
      val refToResolve = refOpt match {
        case Some(r) => IO.pure(r)
        case None    =>
          githubApiGet(s"/repos/${repo.owner}/${repo.repo}").flatMap { body =>
            IO.fromEither(
              parseJson(body)
                .flatMap(_.hcursor.downField("default_branch").as[String])
                .leftMap(e =>
                  new RuntimeException(
                    s"Could not read default_branch from repo metadata: ${e.getMessage}"
                  )
                )
            )
          }
      }
      refToResolve.flatMap { r =>
        githubApiGet(s"/repos/${repo.owner}/${repo.repo}/commits/$r").flatMap {
          body =>
            IO.fromEither(
              parseJson(body)
                .flatMap(_.hcursor.downField("sha").as[String])
                .leftMap(e =>
                  new RuntimeException(
                    s"Could not read sha from commit metadata: ${e.getMessage}"
                  )
                )
            ).map(sha => ResolvedRepo(repo.owner, repo.repo, sha))
        }
      }
  }

/** Pick the highest-semver tag that is an ancestor of `rev`. Returns `None`
  * when no tag is reachable (fresh repo, or branch with no semver tag in its
  * history yet). Tags are matched as `v?<major>.<minor>.<patch>`; tags with
  * pre-release suffixes are ignored to keep the comparison simple.
  *
  * The reachability check uses `/compare/<tag>...<rev>`: if GitHub reports
  * `status == "ahead"` or `"identical"`, the tag is an ancestor. `behind` means
  * the tag is on a divergent branch; `diverged` means both.
  */
case class TagInfo(name: String, sha: String, semver: (Int, Int, Int))

private val SemverTagPattern = """^v?(\d+)\.(\d+)\.(\d+)$""".r

def listSemverTags(
    owner: String,
    repo: String
)(using Client[IO]): IO[List[TagInfo]] =
  githubApiGet(s"/repos/$owner/$repo/tags?per_page=100").flatMap { body =>
    IO.fromEither(
      parseJson(body).leftMap(e =>
        new RuntimeException(s"Failed to parse tags JSON: ${e.getMessage}")
      )
    ).map { json =>
      json.asArray.getOrElse(Vector.empty).toList.flatMap { entry =>
        for {
          name <- entry.hcursor.downField("name").as[String].toOption
          sha <- entry.hcursor
            .downField("commit")
            .downField("sha")
            .as[String]
            .toOption
          sv <- name match {
            case SemverTagPattern(maj, min, pat) =>
              for {
                m <- maj.toIntOption
                n <- min.toIntOption
                p <- pat.toIntOption
              } yield (m, n, p)
            case _ => None
          }
        } yield TagInfo(name, sha, sv)
      }
    }
  }

/** Output of GitHub's compare endpoint for the fields we use. */
case class CompareResult(status: String, aheadBy: Int)

def compareCommits(
    owner: String,
    repo: String,
    base: String,
    head: String
)(using Client[IO]): IO[CompareResult] =
  githubApiGet(s"/repos/$owner/$repo/compare/$base...$head").flatMap { body =>
    IO.fromEither(
      parseJson(body)
        .flatMap { json =>
          val c = json.hcursor
          for {
            status <- c.downField("status").as[String]
            ahead <- c.downField("ahead_by").as[Int]
          } yield CompareResult(status, ahead)
        }
        .leftMap(e =>
          new RuntimeException(
            s"Failed to parse compare JSON: ${e.getMessage}"
          )
        )
    )
  }

/** Format a dynver-style version string.
  * `<latest-reachable-tag>-<ahead>-<short-sha>` when a tag is reachable from
  * `rev` and we're at least one commit ahead; the plain tag (no suffix) when
  * `rev` *is* the tag; `0-unstable-<short-sha>` when no semver tag is
  * reachable.
  */
def computeVersion(
    resolved: ResolvedRepo
)(using Client[IO]): IO[String] = {
  val fallback = s"0-unstable-${resolved.shortRev}"
  listSemverTags(resolved.owner, resolved.repo).flatMap { tags =>
    // Walk tags newest-semver first; the first one we find that is an ancestor
    // (status == ahead | identical) wins. This avoids comparing every tag when
    // the repo's latest is the most likely match.
    val candidates =
      tags.sortBy(_.semver)(using Ordering[(Int, Int, Int)].reverse)
    def firstAncestor(
        remaining: List[TagInfo]
    ): IO[Option[(TagInfo, CompareResult)]] =
      remaining match {
        case Nil       => IO.pure(None)
        case t :: rest =>
          compareCommits(resolved.owner, resolved.repo, t.sha, resolved.rev)
            .flatMap {
              case cmp @ CompareResult("identical" | "ahead", _) =>
                IO.pure(Some((t, cmp)))
              case _ =>
                firstAncestor(rest)
            }
      }
    firstAncestor(candidates).map {
      case None                                       => fallback
      case Some((tag, CompareResult("identical", _))) =>
        tag.name.stripPrefix("v")
      case Some((tag, CompareResult(_, ahead))) =>
        s"${tag.name.stripPrefix("v")}-$ahead-${resolved.shortRev}"
    }
  }
}

/** Prefetch the tarball via `nix-prefetch-url --unpack --print-path`, returning
  * the SRI sha256 and the unpacked store path. We rely on the user's `nix`
  * command being on PATH — this is true for anyone running `scn` outside the
  * sandbox.
  */
def prefetchTarball(resolved: ResolvedRepo): IO[FetchedRepo] = {
  val url = resolved.archiveUrl
  for {
    _ <- step(s"Fetching tarball ${C.dim}$url${C.reset}...")
    out <- exec("nix-prefetch-url", "--unpack", "--print-path", url)
    lines = out.linesIterator.toList.filter(_.nonEmpty)
    parsed <- lines match {
      case base32 :: path :: Nil =>
        for {
          sri <- exec("nix", "hash", "convert", "--hash-algo", "sha256", base32)
            .map(_.trim)
        } yield FetchedRepo(resolved, sri, Path(path))
      case _ =>
        IO.raiseError(
          new RuntimeException(
            s"nix-prefetch-url returned unexpected output:\n$out"
          )
        )
    }
  } yield parsed
}

// --- lock-coords command ---

/** Subset of a coursier-apps channel JSON descriptor we actually use. The full
  * schema lives at https://github.com/coursier/apps — this captures only the
  * `dependencies`, `mainClass`, and `javaOptions` fields. Other fields like
  * `repositories`, `properties`, `exclusions` are ignored for v1; we resolve
  * against Maven Central via the Coursier interface defaults.
  */
case class ContribChannelApp(
    dependencies: List[String],
    mainClass: Option[String],
    javaOptions: List[String]
)
object ContribChannelApp {
  given Decoder[ContribChannelApp] = Decoder.instance { c =>
    for {
      deps <- c.getOrElse[List[String]]("dependencies")(Nil)
      mainClass <- c.get[Option[String]]("mainClass")
      javaOpts <- c.getOrElse[List[String]]("javaOptions")(Nil)
    } yield ContribChannelApp(deps, mainClass, javaOpts)
  }
}

/** A coursier "channel" is a Maven artifact whose resources/ directory holds
  * `<name>.json` app descriptors. We support two shapes:
  *
  *   - `Builtin`: the two well-known channels in github.com/coursier/apps. We
  *     hard-code their GitHub raw paths instead of resolving the channel
  *     artifact from Maven, which keeps the common case network-light (one HTTP
  *     GET per descriptor, no JAR fetch).
  *   - `Maven`: an arbitrary `org:name` channel artifact. We resolve the latest
  *     version via Coursier and read app descriptors from
  *     `<name>/resources/<app>.json` inside the resulting JAR.
  */
enum Channel {
  case Builtin(builtinLabel: String, raw: String)
  case Maven(org: String, name: String)

  def label: String = this match {
    case Builtin(l, _) => l
    case Maven(o, n)   => s"$o:$n"
  }
}

object Channel {
  val Default: Channel = Builtin(
    "default",
    "https://raw.githubusercontent.com/coursier/apps/main/apps/resources"
  )
  val Contrib: Channel = Builtin(
    "contrib",
    "https://raw.githubusercontent.com/coursier/apps/main/apps-contrib/resources"
  )

  /** Parse a `org:name` Maven channel coord. */
  def parseMaven(coord: String): Either[String, Channel] =
    coord.split(":", -1).toList match {
      case org :: name :: Nil if org.nonEmpty && name.nonEmpty =>
        Right(Maven(org, name))
      case _ =>
        Left(
          s"Invalid --channel value '$coord': expected `org:name` (e.g. `io.get-coursier:apps`)."
        )
    }
}

/** Parse a JSON descriptor body into a `ContribChannelApp`. `source` is shown
  * in the error message — e.g. the URL or `org:name` it was read from.
  */
private def parseAppDescriptor(
    name: String,
    source: String,
    body: String
): IO[ContribChannelApp] =
  IO.fromEither(
    parseJson(body)
      .flatMap(_.as[ContribChannelApp])
      .leftMap(e =>
        new RuntimeException(
          s"Failed to parse $name descriptor from $source: ${e.getMessage}"
        )
      )
  )

/** Fetch one app descriptor from a builtin (GitHub-raw) channel. Returns None
  * on 404 so callers can fall back to another channel; raises on other HTTP
  * errors.
  */
private def fetchAppFromBuiltin(
    raw: String,
    name: String
)(using client: Client[IO]): IO[Option[ContribChannelApp]] = {
  val url = s"$raw/$name.json"
  IO.fromEither(
    Uri
      .fromString(url)
      .leftMap(f =>
        new RuntimeException(s"Invalid channel URL $url: ${f.message}")
      )
  ).flatMap { uri =>
    client.run(Request[IO](uri = uri)).use { resp =>
      resp.status match {
        case Status.Ok       => resp.bodyText.compile.string.map(Some(_))
        case Status.NotFound => IO.pure(None)
        case sc              =>
          IO.raiseError(
            new RuntimeException(
              s"Failed to fetch app descriptor $name from $url: HTTP ${sc.code}"
            )
          )
      }
    }
  }.flatMap {
    case None       => IO.pure(None)
    case Some(body) => parseAppDescriptor(name, url, body).map(Some(_))
  }
}

/** Resolve a Maven channel artifact to its JAR. We fetch with `latest.release`,
  * no transitive deps, and pick the artifact whose URL matches the channel
  * coord — Fetch may still return other JARs from the resolution (e.g. parent
  * BOMs) even with transitivity off.
  */
private def fetchChannelJar(
    org: String,
    name: String
)(using Repos): IO[File] = {
  val coord = s"$org:$name"
  val dep = Dependency
    .of(org, name, "latest.release")
    .withTransitive(false)
  val suffix = s"/${org.replace('.', '/')}/$name/"
  fetchArtifacts(dep)
    .map(_.collect {
      case (a, f) if a.getUrl.contains(suffix) && a.getUrl.endsWith(".jar") =>
        f
    })
    .flatMap {
      case head :: _ => IO.pure(head)
      case Nil       =>
        IO.raiseError(
          new RuntimeException(
            s"Could not locate channel JAR for $coord in the resolved artifacts."
          )
        )
    }
}

/** Read `<name>.json` from the root of a JAR. Returns None if the entry is
  * missing.
  */
private def readJarEntry(jar: File, entry: String): IO[Option[String]] =
  IO.blocking {
    val jf = new JarFile(jar)
    try
      Option(jf.getEntry(entry)).map { e =>
        val is = jf.getInputStream(e)
        try new String(is.readAllBytes(), "UTF-8")
        finally is.close()
      }
    finally jf.close()
  }

/** Fetch one app descriptor from a Maven channel. Returns None when the channel
  * JAR has no `<name>.json` entry; raises if the channel coord itself fails to
  * resolve.
  */
private def fetchAppFromMaven(
    org: String,
    artifact: String,
    name: String
)(using Repos): IO[Option[ContribChannelApp]] =
  fetchChannelJar(org, artifact).flatMap { jar =>
    readJarEntry(jar, s"$name.json").flatMap {
      case None       => IO.pure(None)
      case Some(body) =>
        parseAppDescriptor(name, s"$org:$artifact", body).map(Some(_))
    }
  }

/** Fetch one app descriptor from a specific channel. Returns None when the
  * channel doesn't carry the app, so callers can fall back to another.
  */
def fetchAppFromChannel(
    channel: Channel,
    name: String
)(using Repos, Client[IO]): IO[Option[ContribChannelApp]] =
  channel match {
    case Channel.Builtin(_, raw)   => fetchAppFromBuiltin(raw, name)
    case Channel.Maven(org, aname) => fetchAppFromMaven(org, aname, name)
  }

/** Look up an app across the configured channels, in order. Matches coursier's
  * behavior: default channel always searched; contrib channel is added when the
  * caller passes `--contrib`; any user-supplied `--channel ORG:NAME` channels
  * are searched last, in the order given. The first hit wins.
  */
def lookupApp(
    name: String,
    includeContrib: Boolean,
    userChannels: List[Channel]
)(using Repos, Client[IO]): IO[ContribChannelApp] = {
  val channels =
    Channel.Default ::
      (if (includeContrib) List(Channel.Contrib) else Nil) :::
      userChannels
  channels
    .foldLeft(IO.pure(Option.empty[ContribChannelApp])) { (acc, ch) =>
      acc.flatMap {
        case found @ Some(_) => IO.pure(found)
        case None            => fetchAppFromChannel(ch, name)
      }
    }
    .flatMap {
      case Some(app) => IO.pure(app)
      case None      =>
        val labels = channels.map(_.label).mkString(", ")
        IO.raiseError(
          new RuntimeException(
            s"App '$name' not found in any of the searched channels: $labels."
          )
        )
    }
}

/** Parse a coursier coordinate string. Delegates to `Dependency.parse` — it
  * handles both `org:name:version` and the Scala-suffixed `org::name::version`
  * / `org:::name:::version` syntaxes. `scalaBinary` picks how the suffix is
  * expanded (e.g. `_3` vs `_2.13`).
  */
def parseCoursierDep(coord: String, scalaBinary: String): Dependency =
  Dependency.parse(coord, ScalaVersion.of(scalaBinary))

/** Read the `Main-Class` attribute from a JAR's `META-INF/MANIFEST.MF`, if
  * present. Returns None if the JAR has no manifest or no `Main-Class`.
  */
def readMainClassFromJar(file: File): IO[Option[String]] =
  IO.blocking {
    val jar = new JarFile(file)
    try
      Option(jar.getManifest)
        .flatMap(m => Option(m.getMainAttributes.getValue("Main-Class")))
    finally jar.close()
  }

/** The URL suffix produced by Coursier for a `(group, artifact, version)`
  * coord: `<group-as-path>/<artifact>/<version>/<artifact>-<version>.jar`. Used
  * to pick out the user's directly-passed deps from a transitive resolution
  * result.
  */
def jarUrlSuffix(dep: Dependency): String = {
  val m = dep.getModule
  val group = m.getOrganization.replace('.', '/')
  val name = m.getName
  val version = dep.getVersion
  s"/$group/$name/$version/$name-$version.jar"
}

/** Discover `Main-Class` by inspecting the manifests of the JARs corresponding
  * to the user-supplied direct deps. Errors if no direct dep declares a
  * `Main-Class`, or if multiple direct deps disagree.
  */
def autoDiscoverMainClass(
    parsedDeps: List[Dependency],
    artifacts: List[(Artifact, File)]
): IO[String] = {
  val urlToFile = artifacts.map { case (a, f) => a.getUrl -> f }.toMap
  val directJars: List[(Dependency, File)] = parsedDeps.flatMap { dep =>
    val suffix = jarUrlSuffix(dep)
    urlToFile.collectFirst {
      case (url, file) if url.endsWith(suffix) => dep -> file
    }
  }
  for {
    _ <- IO.raiseWhen(directJars.isEmpty)(
      new RuntimeException(
        "Auto-discovery of --main-class failed: could not match any --dep coordinate to a resolved JAR. Pass --main-class explicitly."
      )
    )
    candidates <- directJars.traverse { case (dep, file) =>
      readMainClassFromJar(file).map(dep -> _)
    }
    withMain = candidates.collect { case (dep, Some(mc)) => dep -> mc }
    result <- withMain match {
      case Nil =>
        IO.raiseError(
          new RuntimeException(
            s"Auto-discovery of --main-class failed: none of the --dep JARs declare a Main-Class in their manifest (checked: ${directJars
                .map(_._1)
                .mkString(", ")}). Pass --main-class explicitly."
          )
        )
      case (_, mc) :: rest if rest.forall(_._2 == mc) =>
        info(
          s"Discovered --main-class ${C.bold}$mc${C.reset} from JAR manifest"
        )
          .as(mc)
      case multiple =>
        val listed = multiple
          .map { case (dep, mc) => s"  - $dep -> $mc" }
          .mkString("\n")
        IO.raiseError(
          new RuntimeException(
            s"Auto-discovery of --main-class failed: --dep JARs declare conflicting Main-Class values:\n$listed\nPass --main-class explicitly."
          )
        )
    }
  } yield result
}

/** Resolve a set of coords transitively, hash all resulting JARs, and produce
  * the `coursier-app` lockfile content. If `mainClass` is None, attempt to
  * discover it from the manifest of the directly-passed deps' JARs.
  */
def computeCoursierAppLock(
    deps: List[String],
    mainClass: Option[String],
    javaOptions: List[String],
    scalaBinary: String
)(using HashCache, Repos): IO[String] = {
  val parsedDeps = deps.map(parseCoursierDep(_, scalaBinary))
  for {
    _ <- step("Resolving Coursier dependencies...")
    artifacts <- fetchArtifacts(parsedDeps*)
    _ <- info(
      s"Resolved ${C.bold}${artifacts.size}${C.reset} artifacts (transitive)"
    )
    resolvedMainClass <- mainClass match {
      case Some(mc) => IO.pure(mc)
      case None     => autoDiscoverMainClass(parsedDeps, artifacts)
    }
    _ <- step("Hashing JARs...")
    jarEntries <- artifacts
      .filter { case (artifact, _) => artifact.getUrl.endsWith(".jar") }
      .traverse { case (artifact, file) =>
        val url = artifact.getUrl
        val path = Path.fromNioPath(file.toPath)
        sha256Base64(path).map(hash => ArtifactEntry(url, hash))
      }
    sorted = jarEntries.distinctBy(_.url).sortBy(_.url)
    lock = CoursierAppLock(
      version = 9,
      kind = "coursier-app",
      mainClass = resolvedMainClass,
      javaOptions = javaOptions,
      dependencies = sorted
    )
  } yield lockfilePrinter.print(lock.asJson) + "\n"
}

def lockCoords(
    opts: LockCoordsOptions,
    appName: Option[String]
)(using Client[IO]): IO[ExitCode] = withHashCache {
  given Repos = Repos(opts.repository.distinct, opts.noDefaultRepositories)
  for {
    _ <- opts.repository.distinct.traverse_(url =>
      info(s"Extra repository: ${C.bold}$url${C.reset}")
    )
    code <- appName match {
      case Some(name) =>
        for {
          userChannels <- IO.fromEither(
            opts.channel
              .traverse(Channel.parseMaven)
              .leftMap(new RuntimeException(_))
          )
          channelLabels =
            ("default" :: (if (opts.contrib) List("contrib") else Nil)) :::
              userChannels.map(_.label)
          _ <- info(
            s"Looking up ${C.bold}$name${C.reset} in channels (${channelLabels.mkString(" + ")})..."
          )
          app <- lookupApp(name, opts.contrib, userChannels)
          mainClass <- app.mainClass match {
            // Descriptors mark optional mainClass fields with a trailing `?`
            // (e.g. scalafmt's "org.scalafmt.cli.Cli?"); we just strip it.
            case Some(mc) => IO.pure(mc.stripSuffix("?"))
            case None     =>
              IO.raiseError(
                new RuntimeException(
                  s"App $name has no mainClass field in its descriptor. Use raw `--dep ... --main-class ...` instead."
                )
              )
          }
          // Descriptor's deps win; CLI --dep is treated as additive.
          deps = app.dependencies ++ opts.dep
          content <- computeCoursierAppLock(
            deps,
            Some(mainClass),
            app.javaOptions,
            opts.scalaBinary
          )
          _ <- writeCoordsLock(opts.output, content)
        } yield ExitCode.Success

      case None =>
        if (opts.dep.isEmpty)
          error(
            "Pass an app name (e.g. `scala-cli-nix lock-coords smithy4s --contrib`) or `--dep org:name:version`."
          ).as(ExitCode.Error)
        else
          for {
            content <- computeCoursierAppLock(
              opts.dep,
              opts.mainClass,
              Nil,
              opts.scalaBinary
            )
            _ <- writeCoordsLock(opts.output, content)
          } yield ExitCode.Success
    }
  } yield code
}

private def writeCoordsLock(
    outputOpt: Option[String],
    content: String
): IO[Unit] =
  for {
    cwd <- Files[IO].currentWorkingDirectory
    target = outputOpt match {
      case Some(p) =>
        val path = Path(p)
        if (path.isAbsolute) path else cwd / p
      case None => cwd / "scala.lock.json"
    }
    existing <- Files[IO]
      .exists(target)
      .ifM(readFile(target), IO.pure(""))
    _ <-
      if (existing == content) info("Lock is up to date.")
      else
        step(s"Writing ${target.fileName}...") *>
          writeFile(target, content) *>
          success(s"Wrote ${C.bold}${target.fileName}${C.reset}")
  } yield ()

// --- dedup-cache command ---

private def formatBytes(bytes: Long): String =
  if (bytes < 1024) s"${bytes} B"
  else if (bytes < 1024 * 1024) f"${bytes.toDouble / 1024}%.1f KB"
  else if (bytes < 1024 * 1024 * 1024)
    f"${bytes.toDouble / (1024 * 1024)}%.1f MB"
  else f"${bytes.toDouble / (1024 * 1024 * 1024)}%.1f GB"

/** Walk all JAR/POM files in the Coursier cache, find those that already exist
  * verbatim in the Nix store, and replace them with symlinks — freeing the
  * duplicated disk space while keeping Coursier's cache layout intact.
  *
  * Discovery:
  *   1. List `/nix/store` at depth 1 and index every `*.jar` / `*.pom` file by
  *      its basename (everything after the 32-char hash prefix).
  *   2. Walk the Coursier cache recursively, skipping existing symlinks.
  *   3. For each regular `.jar` / `.pom` file, look up candidates in the index
  *      by basename, then confirm identity by comparing file sizes and SHA-256
  *      hashes before counting it as a duplicate.
  *
  * Sidecars (`.sha1`, `.sha256`, etc.) are left untouched — they record the
  * content hash of the artifact, which does not change when the artifact is
  * replaced by a symlink.
  *
  * GC resistance: by default, symlinks into `/nix/store` may dangle after
  * `nix store gc` if the referenced paths are no longer needed by any installed
  * profile. Pass `--gc-roots` to also register them in
  * `/nix/var/nix/gcroots/per-user/<user>/scala-cli-nix-dedup/`.
  */
def dedupCache(opts: DedupCacheOptions): IO[ExitCode] = withHashCache {
  val nixStore = Path("/nix/store")

  for {
    nixStoreExists <- Files[IO].exists(nixStore)
    result <-
      if (!nixStoreExists)
        error("No Nix store found at /nix/store.").as(ExitCode.Error)
      else
        for {
          _ <- step("Scanning Nix store for JAR/POM files...")
          // Nix store paths: /nix/store/<32-char-base32-hash>-<original-name>
          // We strip the 33-character prefix (<hash> + '-') to get the basename.
          nixIndex <- Files[IO]
            .list(nixStore)
            .filter { p =>
              val n = p.fileName.toString
              n.endsWith(".jar") || n.endsWith(".pom")
            }
            .compile
            .toList
            .map(_.groupMap(p => p.fileName.toString.drop(33))(identity))
          _ <- info(
            s"Indexed ${nixIndex.values.map(_.size).sum} JAR/POM files in the Nix store"
          )

          _ <- step("Scanning Coursier cache for duplicates...")
          duplicates <- Files[IO]
            .walk(cachePath)
            .evalMap { p =>
              Files[IO]
                .getBasicFileAttributes(p, followLinks = false)
                .map(a => Option.when(a.isRegularFile)(p))
            }
            .collect { case Some(p) => p }
            .filter { p =>
              val n = p.fileName.toString
              n.endsWith(".jar") || n.endsWith(".pom")
            }
            .evalMap { cacheFile =>
              val basename = cacheFile.fileName.toString
              nixIndex.get(basename) match {
                case None             => IO.pure(None)
                case Some(candidates) =>
                  for {
                    cacheSize <- Files[IO]
                      .getBasicFileAttributes(cacheFile)
                      .map(_.size)
                    matched <- candidates.findM { nixPath =>
                      Files[IO]
                        .getBasicFileAttributes(nixPath)
                        .flatMap { nixAttrs =>
                          if (nixAttrs.size != cacheSize) IO.pure(false)
                          else
                            sha256Base64(cacheFile).flatMap { h1 =>
                              sha256Base64(nixPath).map(_ == h1)
                            }
                        }
                        .handleError(_ => false)
                    }
                  } yield matched
                    .map(nixPath => (cacheFile, nixPath, cacheSize))
              }
            }
            .collect { case Some(t) => t }
            .compile
            .toList

          exitCode <-
            if (duplicates.isEmpty)
              info("No duplicates found.").as(ExitCode.Success)
            else {
              val totalBytes = duplicates.map(_._3).sum
              for {
                _ <- errln("")
                _ <- errln(
                  s"Found ${C.bold}${duplicates.size}${C.reset} duplicate files " +
                    s"(${C.bold}${formatBytes(totalBytes)}${C.reset} total):"
                )
                _ <- duplicates.traverse_ { case (src, dst, size) =>
                  errln(s"  ${C.dim}$src${C.reset}") *>
                    errln(
                      s"    -> ${C.green}$dst${C.reset} (${formatBytes(size)})"
                    )
                }
                _ <- errln("")
                proceed <-
                  if (opts.yes) IO.pure(true)
                  else
                    IO.blocking(
                      scala.io.StdIn.readLine(
                        s"Replace ${duplicates.size} files with symlinks? [y/N] "
                      )
                    ).map(r => r != null && (r == "y" || r == "Y"))
                exitCode <-
                  if (!proceed)
                    info("Aborted.").as(ExitCode.Success)
                  else
                    for {
                      _ <- step("Replacing files with symlinks...")
                      _ <- duplicates.traverse_ { case (src, dst, _) =>
                        Files[IO].delete(src) *>
                          Files[IO].createSymbolicLink(src, dst)
                      }
                      _ <- IO.whenA(opts.gcRoots) {
                        val username =
                          sys.props.getOrElse("user.name", "unknown")
                        val gcRootsDir =
                          Path(
                            s"/nix/var/nix/gcroots/per-user/$username/scala-cli-nix-dedup"
                          )
                        Files[IO].createDirectories(gcRootsDir) *>
                          duplicates
                            .traverse_ { case (_, nixPath, _) =>
                              val linkName = nixPath.fileName.toString
                              Files[IO]
                                .createSymbolicLink(
                                  gcRootsDir / linkName,
                                  nixPath
                                )
                                .handleError(_ => ())
                            } *>
                          info(
                            s"Created GC roots in ${C.dim}$gcRootsDir${C.reset}"
                          )
                      }
                      _ <- errln("")
                      _ <- success(
                        s"Replaced ${C.bold}${duplicates.size}${C.reset} files with symlinks, " +
                          s"freed ${C.bold}${formatBytes(totalBytes)}${C.reset}"
                      )
                    } yield ExitCode.Success
              } yield exitCode
            }
        } yield exitCode
  } yield result
}

// --- sbt lock command ---
//
// Locking an sbt project means asking sbt itself what the build looks like: we
// inject one-off tasks that print JSON manifests (modules, Scala versions,
// main classes, sources, declared dependencies, plugins), then feed the
// coordinates through the same Coursier resolution + hashing pipeline the
// scala-cli path uses. Unlike that path, the *build* also needs sbt itself
// available offline, so we additionally lock the launcher, sbt's own boot
// classpath, the scalaInstance and the compiler bridge.

private val SbtManifestBegin = "##SCN_MANIFEST_BEGIN##"
private val SbtManifestEnd = "##SCN_MANIFEST_END##"

/** The sbt task we inject to read the build, written to `scn-manifest.sbt` in
  * the project root and deleted afterwards.
  *
  * `ScopeFilter(inAnyProject)` plus `.all(...)` is what makes this
  * multi-module: every setting is read once per project in the build, in a
  * stable order, so one task invocation describes the whole build. Note that
  * sbt synthesizes an aggregate root project for the build's base directory
  * when `build.sbt` doesn't define one; it shows up here like any other module,
  * with no sources and no main class.
  *
  * Plugins are read from the same task, out of the loaded build's plugin data,
  * rather than by running a second task inside the meta-build. `reload plugins`
  * / `reload return` would be the idiomatic way to reach `project/`, but sbt 2
  * removed those commands.
  *
  * `Compile / unmanagedSources` (not `sources`) is deliberate: `sources`
  * includes generated files under `target/`, which don't exist in the sandbox
  * and would be recorded as phantom paths. Generators that are self-contained
  * re-run inside the sandbox anyway.
  *
  * `Compile / packageBin / artifactPath` is a *setting*, so reading it costs
  * nothing. `Compile / mainClass` is a task that compiles the project — which
  * is why locking an sbt project builds it once, at lock time, where there is
  * still a network.
  *
  * The key must be a `val` (`val scnManifest = taskKey[...]`) rather than
  * constructed inline as `TaskKey[Unit]("scnManifest") := ...`. sbt 1 accepts
  * either, but sbt 2 builds its key index from the build definition's `val`
  * declarations, so the inline form compiles fine and then isn't addressable
  * from the command line: `Not a valid key: scnManifest`.
  *
  * Statements have to be declarations too — a bare `println(...)` at the top
  * level of a `.sbt` file is a compile error in sbt 2.
  *
  * `scnManifest / aggregate := false` is load-bearing on sbt 2. There, bare
  * settings in a root `.sbt` file are applied to *every* subproject (sbt 1
  * scopes them to the root project only), so each subproject gets its own
  * `scnManifest`, and running the key from an aggregating root would run all of
  * them in parallel. Every copy prints the whole build's manifest, and the
  * sentinel blocks interleave on stdout into something that isn't JSON. Turning
  * aggregation off for the key leaves exactly one run, in the root project,
  * which already describes every module.
  *
  * `@transient` on the key is load-bearing on sbt 2, which caches task results
  * to disk. Without it this task doesn't even compile there — sbt 2 wants a
  * `sjsonnew.HashWriter` for the whole input tuple and there is none for
  * `ResolvedProject` / `ModuleID` / `VirtualFileRef` — and were a `HashWriter`
  * somehow found, the second lock of an unchanged project would be a cache hit
  * that prints nothing, failing on the missing sentinels. `@transient` is the
  * opt-out sbt 2 itself suggests (alongside `Def.uncached`, which sbt 1 doesn't
  * have); being a plain Scala annotation, sbt 1 just ignores it.
  *
  * JSON is printed by hand rather than via a library: the meta-build has no
  * JSON dependency and adding one would mean resolving it at an awkward moment.
  * Output is sentinel-delimited so sbt's own logging can be discarded.
  *
  * We don't ask sbt for scalaInstance / compiler-bridge paths. The CLI
  * re-resolves both from canonical coordinates instead, which routes them
  * through `collectEntries` and so captures the parent POMs, imported BOMs and
  * evicted-version POMs that offline resolution needs.
  */
private def sbtManifestSbt(scanKeys: List[String]): String =
  SbtManifestSbtBase + sbtScanKeysSbt(scanKeys)

private val SbtManifestSbtBase: String =
  """@transient val scnManifest = taskKey[Unit]("scala-cli-nix build manifest")
    |val scnAllProjects = ScopeFilter(inAnyProject)
    |
    |scnManifest / aggregate := false
    |
    |scnManifest := {
    |  val projs = thisProject.all(scnAllProjects).value
    |  val svs = scalaVersion.all(scnAllProjects).value
    |  val sbvs = scalaBinaryVersion.all(scnAllProjects).value
    |  // sbt 2's `platform` ("jvm", "sjs1", "native0.5"), by name: sbt 1 has no
    |  // such key, and reads this as undefined in every project.
    |  val platforms = SettingKey[String]("platform").?.all(scnAllProjects).value
    |  val mcs = (Compile / mainClass).all(scnAllProjects).value
    |  val libs = libraryDependencies.all(scnAllProjects).value
    |  val mainSrcs = (Compile / unmanagedSources).all(scnAllProjects).value
    |  val mainResDirs = (Compile / unmanagedResourceDirectories).all(scnAllProjects).value
    |  val testSrcs = (Test / unmanagedSources).all(scnAllProjects).value
    |  val testResDirs = (Test / unmanagedResourceDirectories).all(scnAllProjects).value
    |  val pkgBins = (Compile / packageBin / artifactPath).all(scnAllProjects).value
    |  val buildBase = (ThisBuild / baseDirectory).value.toPath
    |  val sbtVer = sbtVersion.value
    |  val scalaBootVersion = scala.util.Properties.versionNumberString
    |  val scnConverter = fileConverter.value
    |  // The launcher's own view of its boot layout: `scalaProvider.jars` is
    |  // what lives in `<boot>/scala-<v>/lib/` and `mainClasspath` is what
    |  // lives in `<boot>/scala-<v>/org.scala-sbt/sbt/<sbtVersion>/`. Reporting
    |  // the real file list beats reconstructing it from Maven coordinates:
    |  // the two sbt generations lay `lib/` out differently (sbt 1 unversions
    |  // scala-compiler/library/reflect; sbt 2 keeps versioned Scala 3 names
    |  // plus an unversioned scala-library.jar), and that is sbt's business to
    |  // know, not ours to guess.
    |  val scnProvider = appConfiguration.value.provider
    |  val scnBootDir = scnProvider.scalaProvider.launcher.bootDirectory.toPath
    |  val scnBootFiles =
    |    (scnProvider.scalaProvider.jars.toSeq ++ scnProvider.mainClasspath.toSeq).distinct
    |
    |  def q(s: String): String =
    |    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    |  def arr(items: Seq[String]): String = items.mkString("[", ",", "]")
    |  def obj(entries: Seq[(String, String)]): String =
    |    entries.map { case (k, v) => q(k) + ":" + v }.mkString("{", ",", "}")
    |  // sbt 1 hands back a java.io.File here; sbt 2 runs on virtual paths and
    |  // hands back an xsbti.VirtualFileRef whose toString is placeholder-based
    |  // ("${OUT}/jvm/scala-3.9.0/..."). `fileConverter` exists in both and maps
    |  // either back to a real path, so this stays version-agnostic rather than
    |  // hardcoding what ${OUT} expands to.
    |  def realPath(a: Any): java.nio.file.Path = a match {
    |    case f: java.io.File => f.toPath
    |    case other => scnConverter.toPath(other.asInstanceOf[xsbti.VirtualFileRef])
    |  }
    |  val scnCsrCacheDir = realPath(csrCacheDirectory.value).toString
    |  // Paths are recorded relative to the build root, which is what the
    |  // sandbox sees as its source tree. Anything outside it (a symlinked
    |  // source dir, say) has no in-sandbox equivalent and is dropped.
    |  def rel(a: Any): Option[String] = {
    |    val r = buildBase.relativize(realPath(a)).toString
    |    if (r.startsWith("..") || r.isEmpty) None else Some(r)
    |  }
    |  def relAll(fs: Seq[File]): Seq[String] = fs.flatMap(rel).distinct.sorted
    |
    |  def isScalaStd(m: ModuleID): Boolean =
    |    m.organization == "org.scala-lang" &&
    |      (m.name == "scala-library" || m.name == "scala3-library" ||
    |       m.name == "scala-compiler" || m.name == "scala3-compiler" ||
    |       m.name == "scala-reflect")
    |  // Classify each `;`-separated configuration mapping on a ModuleID:
    |  // standard main scopes stay together, `test*` goes into test scope, and
    |  // custom configurations (e.g. `% Smithy4s`) are grouped separately so
    |  // resolving them in `computeSbtLock` cannot evict a Compile dependency
    |  // (or vice versa).
    |  val mainScopes = Set(
    |    "", "compile", "runtime", "default", "provided", "optional",
    |    "compile-internal", "runtime-internal"
    |  )
    |  def depScopes(m: ModuleID): Seq[String] =
    |    m.configurations match {
    |      case None => Seq("compile")
    |      case Some(cfg) =>
    |        cfg.split(";").toSeq.map { seg =>
    |          val arrow = seg.indexOf("->")
    |          val left = if (arrow < 0) seg else seg.substring(0, arrow)
    |          left.trim.toLowerCase
    |        }.distinct
    |    }
    |  // On sbt 2 a cross-versioned module is also suffixed with its platform
    |  // when that is not the JVM: `"org.scala-js" %% "scalajs-dom"` in a
    |  // Scala.js project is scalajs-dom_sjs1_3. The module's own platform
    |  // (`.platform(...)`, which plugins set on their JVM-side artifacts) wins
    |  // over the project's. `platformOpt` is sbt 2's, so it is read reflectively.
    |  def platformOpt(m: ModuleID): Option[String] =
    |    scala.util.Try(m.getClass.getMethod("platformOpt").invoke(m))
    |      .toOption
    |      .collect { case Some(p: String) => p }
    |  def depJson(m: ModuleID, sv: String, sbv: String, projectPlatform: Option[String]): String = {
    |    val platform = platformOpt(m).orElse(projectPlatform).filter(_ != "jvm")
    |    val name = CrossVersion(m.crossVersion, sv, sbv)
    |      .map(cross => cross(platform.fold(m.name)(p => m.name + "_" + p)))
    |      .getOrElse(m.name)
    |    "{\"groupId\":" + q(m.organization) + ",\"artifactId\":" + q(name) +
    |      ",\"version\":" + q(m.revision) + "}"
    |  }
    |
    |  val moduleJson = projs.zipWithIndex.map { case (p, i) =>
    |    val sv = svs(i)
    |    val sbv = sbvs(i)
    |    val platform = platforms(i)
    |    val declared = libs(i).filterNot(isScalaStd).distinct
    |    val mainDeps = declared
    |      .filter(m => depScopes(m).exists(mainScopes.contains))
    |      .map(m => depJson(m, sv, sbv, platform))
    |    val testDeps = declared
    |      .filter(m => depScopes(m).exists(_.startsWith("test")))
    |      .map(m => depJson(m, sv, sbv, platform))
    |    val customByScope = declared
    |      .flatMap { m =>
    |        val j = depJson(m, sv, sbv, platform)
    |        depScopes(m)
    |          .filterNot(s => mainScopes.contains(s) || s.startsWith("test"))
    |          .map(s => (s, j))
    |      }
    |      .groupBy(_._1)
    |      .toSeq
    |      .sortBy(_._1)
    |      .map { case (scope, pairs) => (scope, arr(pairs.map(_._2).distinct)) }
    |    val mainJson = mcs(i) match { case Some(m) => q(m); case None => "null" }
    |    val pkgBin = rel(pkgBins(i)).getOrElse("")
    |    "{\"id\":" + q(p.id) +
    |      ",\"scalaVersion\":" + q(sv) +
    |      ",\"mainClass\":" + mainJson +
    |      ",\"packageBin\":" + q(pkgBin) +
    |      ",\"dependsOn\":" + arr(p.dependencies.map(d => q(d.project.project))) +
    |      ",\"sources\":" + arr(relAll(mainSrcs(i)).map(q)) +
    |      ",\"resourceDirs\":" + arr(relAll(mainResDirs(i).filter(_.exists)).map(q)) +
    |      ",\"dependencies\":" + arr(mainDeps) +
    |      ",\"customDependencies\":" + obj(customByScope) +
    |      ",\"testSources\":" + arr(relAll(testSrcs(i)).map(q)) +
    |      ",\"testResourceDirs\":" + arr(relAll(testResDirs(i).filter(_.exists)).map(q)) +
    |      ",\"testDependencies\":" + arr(testDeps) + "}"
    |  }
    |
    |  // Plugins come from the meta-build's own resolution, reachable from
    |  // here via the loaded build's plugin data. `reload plugins` would be
    |  // the obvious route but sbt 2 removed that command, and this works on
    |  // both. Report per-configuration modules together with their resolved
    |  // artifact file paths so the CLI can lock the cached files directly
    |  // (preserving custom plugin resolvers, Ivy layouts, classifiers and
    |  // per-configuration versions) and fall back to per-configuration forced
    |  // resolution only for artifacts outside the Coursier cache.
    |  val pluginReport = sbt.Project
    |    .extract(state.value)
    |    .currentUnit
    |    .unit
    |    .plugins
    |    .pluginData
    |    .report
    |  def attr(m: ModuleID, k: String): Option[String] =
    |    m.extraAttributes.get("e:" + k).orElse(m.extraAttributes.get(k))
    |  // sbt 1 reports a plugin under its *unsuffixed* name plus sbtVersion /
    |  // scalaVersion marker attributes; the published Maven artifact is
    |  // `<name>_<scalaVersion>_<sbtVersion>` (sbt-buildinfo_2.12_1.0). sbt 2
    |  // reports the suffixed name directly (sbt-assembly_sbt2_3) and carries
    |  // no markers. Requiring *both* markers is what distinguishes the two,
    |  // and it also excludes unrelated artifacts that happen to carry other
    |  // extra attributes (scala3-sbt-bridge has info.* ones).
    |  def pluginDepJson(m: ModuleID): String = {
    |    val name = (attr(m, "scalaVersion"), attr(m, "sbtVersion")) match {
    |      case (Some(scalaBin), Some(sbtBin)) =>
    |        m.name + "_" + scalaBin + "_" + sbtBin
    |      case _ => m.name
    |    }
    |    "{\"groupId\":" + q(m.organization) + ",\"artifactId\":" + q(name) +
    |      ",\"version\":" + q(m.revision) + "}"
    |  }
    |  val pluginConfigsJson = pluginReport.toSeq
    |    .flatMap(_.configurations)
    |    .map { cfg =>
    |      val mods = cfg.modules
    |        .filterNot(_.evicted)
    |        .map { mr =>
    |          val files = mr.artifacts.map(a => q(realPath(a._2).toString)).distinct.sorted
    |          "{\"dep\":" + pluginDepJson(mr.module) + ",\"files\":" + arr(files) + "}"
    |        }
    |        .distinct
    |      arr(mods)
    |    }
    |    .filterNot(_ == "[]")
    |    .distinct
    |  val bootFileJson = scnBootFiles.map { f =>
    |    q(scnBootDir.relativize(f.toPath).toString)
    |  }
    |  val extraJson = scnExtraDependencies.value.distinct.sorted
    |  val payload =
    |    "{\"bootFiles\":" + arr(bootFileJson) +
    |      ",\"extraDependencies\":" + arr(extraJson) +
    |      ",\"bootDirectory\":" + q(scnBootDir.toString) +
    |      ",\"coursierCache\":" + q(scnCsrCacheDir) +
    |      ",\"sbtVersion\":" + q(sbtVer) +
    |      ",\"scalaBootVersion\":" + q(scalaBootVersion) +
    |      ",\"pluginConfigs\":" + arr(pluginConfigsJson) +
    |      ",\"modules\":" + arr(moduleJson) + "}"
    |  // One `println`, so nothing else writing to stdout can land between the
    |  // sentinels and the payload.
    |  println("##SCN_MANIFEST_BEGIN##\n" + payload + "\n##SCN_MANIFEST_END##")
    |}
    |""".stripMargin

/** The `--scan-key` half of `scn-manifest.sbt`: `scnExtraDependencies`, the
  * coordinates every scanned key holds, in every project that defines it.
  *
  * A scanned key is one whose value is a `Seq[ModuleID]` that something
  * resolves *outside* the project's `update` — typically a plugin task that
  * builds a synthetic module and runs `dependencyResolution` on it at task time
  * (smithy4s' `Compile / smithy4sAllExternalDependencies`). The module locks
  * never see those artifacts, so the sandbox has to be told about them.
  *
  * Each key is spliced in verbatim as a Scala expression, so it is written the
  * way `build.sbt` would write it (`Compile / smithy4sAllExternalDependencies`)
  * and plugin `autoImport`s are in scope. It is read in each project that
  * defines it (`getOpt`; a `ScopeFilter` with `.all` fails on an undefined key
  * rather than skipping it), so one key may name something only some projects
  * have. Per project rather than via `scnAllProjects` also because a
  * cross-versioned coordinate needs that project's own Scala version for its
  * suffix.
  */
private def sbtScanKeysSbt(scanKeys: List[String]): String = {
  val body =
    if (scanKeys.isEmpty) "Seq.empty[String]"
    else {
      val perKey = scanKeys
        .map { k =>
          s"""      { val k = ref / ($k)
             |        if (scnExtracted.getOpt(k).isEmpty) Nil
             |        else List(Def.task { scnDepsJson(k.value, (ref / scalaVersion).value, (ref / scalaBinaryVersion).value) }) }""".stripMargin
        }
        .mkString(",\n")
      s"""Def.taskDyn {
         |    val scnExtracted = Project.extract(state.value)
         |    loadedBuild.value.allProjectRefs.map(_._1).flatMap { ref =>
         |      List(
         |$perKey
         |      ).flatten
         |    }.join.map(_.flatten)
         |  }.value""".stripMargin
    }
  // Raw (non-interpolated) literal: `s"..."` would process the backslash
  // escapes the generated JSON quoting relies on.
  """
     |@transient val scnExtraDependencies = taskKey[Seq[String]]("scala-cli-nix --scan-key coordinates")
     |
     |def scnDepsJson(ms: Seq[ModuleID], sv: String, sbv: String): Seq[String] =
     |  ms.map { m =>
     |    def q(s: String): String =
     |      "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
     |    val name = CrossVersion(m.crossVersion, sv, sbv)
     |      .map(_(m.name))
     |      .getOrElse(m.name)
     |    "{\"groupId\":" + q(m.organization) + ",\"artifactId\":" + q(name) +
     |      ",\"version\":" + q(m.revision) + "}"
     |  }
     |
     |scnExtraDependencies := """.stripMargin + body + "\n"
}

case class SbtManifestDep(groupId: String, artifactId: String, version: String)
    derives Decoder {
  def toDependency: Dependency = Dependency.of(groupId, artifactId, version)
}

case class SbtPluginModule(
    dep: SbtManifestDep,
    files: List[String]
) derives Decoder

case class SbtManifestModule(
    id: String,
    scalaVersion: String,
    mainClass: Option[String],
    packageBin: String,
    dependsOn: List[String],
    sources: List[String],
    resourceDirs: List[String],
    dependencies: List[SbtManifestDep],
    customDependencies: Map[String, List[SbtManifestDep]],
    testSources: List[String],
    testResourceDirs: List[String],
    testDependencies: List[SbtManifestDep]
)

object SbtManifestModule {
  given Decoder[SbtManifestModule] = Decoder.instance { c =>
    for {
      id <- c.get[String]("id")
      scalaVersion <- c.get[String]("scalaVersion")
      mainClass <- c.get[Option[String]]("mainClass")
      packageBin <- c.get[String]("packageBin")
      dependsOn <- c.get[List[String]]("dependsOn")
      sources <- c.get[List[String]]("sources")
      resourceDirs <- c.get[List[String]]("resourceDirs")
      dependencies <- c.get[List[SbtManifestDep]]("dependencies")
      customDependencies <- c
        .getOrElse[Map[String, List[SbtManifestDep]]]("customDependencies")(
          Map.empty
        )
      testSources <- c.get[List[String]]("testSources")
      testResourceDirs <- c.get[List[String]]("testResourceDirs")
      testDependencies <- c.get[List[SbtManifestDep]]("testDependencies")
    } yield SbtManifestModule(
      id,
      scalaVersion,
      mainClass,
      packageBin,
      dependsOn,
      sources,
      resourceDirs,
      dependencies,
      customDependencies,
      testSources,
      testResourceDirs,
      testDependencies
    )
  }
}

case class SbtManifest(
    sbtVersion: String,
    scalaBootVersion: String,
    bootDirectory: String,
    coursierCache: Option[String],
    bootFiles: List[String],
    pluginConfigs: List[List[SbtPluginModule]],
    modules: List[SbtManifestModule],
    extraDependencies: List[SbtManifestDep]
) derives Decoder

/** Decide which `--scan-key` expressions `lock-sbt` should evaluate:
  *   - `--clear-scan-keys` resets persisted keys to empty (cannot be combined
  *     with `--scan-key`).
  *   - Passing one or more `--scan-key` replaces persisted keys.
  *   - Omitting both carries forward the keys recorded in the existing
  *     lockfile.
  */
def resolveScanKeys(
    cliKeys: List[String],
    clear: Boolean,
    persistedKeys: List[String]
): Either[String, List[String]] =
  if (clear && cliKeys.nonEmpty)
    Left("Cannot pass both --scan-key and --clear-scan-keys.")
  else if (clear) Right(Nil)
  else if (cliKeys.nonEmpty) Right(cliKeys.distinct)
  else Right(persistedKeys)

/** Partition meta-build plugin configurations into:
  *   1. `(url, localPath)` pairs for artifacts already present under one of
  *      `cacheRoots` (`http://` / `https://` Coursier cache entries), which can
  *      be locked directly without re-resolving.
  *   2. Deduplicated `(uncoveredDeps, forcedConfigDeps)` pairs for
  *      configurations that contain at least one module needing fallback
  *      Coursier resolution (because it has no artifact files, e.g. a POM-only
  *      aggregator, or has a non-boot file outside the Coursier cache). Passing
  *      only `uncoveredDeps` as roots while forcing `forcedConfigDeps` avoids
  *      re-fetching cached plugins (which may come from custom resolvers in
  *      `project/plugins.sbt`).
  *
  * Files inside `bootDir` are ignored (they are already covered by the locked
  * sbt toolchain).
  */
def partitionPluginConfigs(
    configs: List[List[SbtPluginModule]],
    cacheRoots: List[Path],
    bootDir: Option[Path]
): (
    List[(String, Path)],
    List[(List[SbtManifestDep], List[SbtManifestDep])]
) = {
  val bootPrefix = bootDir.map(_.toString.stripSuffix("/") + "/")
  def isBootFile(p: String): Boolean = bootPrefix.exists(p.startsWith)
  def mapCached(p: String): Option[(String, Path)] = {
    val path = Path(p)
    cacheRoots.collectFirst(Function.unlift { root =>
      urlForCachePathIn(root, path).map(url => (url, path))
    })
  }

  val (directNested, fallbackNested) = configs.map { cfg =>
    val perMod = cfg.map { pm =>
      val nonBoot = pm.files.filterNot(isBootFile)
      val mapped = nonBoot.flatMap(mapCached)
      val fullyCovered =
        if (pm.files.isEmpty) false
        else mapped.size == nonBoot.size
      (pm.dep, mapped, !fullyCovered)
    }
    val direct = perMod.flatMap(_._2)
    val uncovered = perMod.collect { case (dep, _, true) => dep }.distinct
    val fallback =
      if (uncovered.nonEmpty) List((uncovered, cfg.map(_.dep).distinct))
      else Nil
    (direct, fallback)
  }.unzip

  (
    directNested.flatten.distinctBy(_._1),
    fallbackNested.flatten.distinct
  )
}

/** Transitive closure of the sbt projects `id` depends on, excluding `id`
  * itself. `direct` maps each project id to its immediate `dependsOn` ids.
  *
  * Cycles can't occur in a well-formed sbt build, but a malformed one shouldn't
  * hang the locker, so visited ids are tracked. The result is sorted for
  * lockfile determinism; sbt works out the actual build order itself.
  */
def transitiveInternalDeps(
    direct: Map[String, List[String]],
    id: String
): List[String] = {
  @scala.annotation.tailrec
  def loop(frontier: List[String], seen: Set[String]): Set[String] =
    frontier match {
      case Nil                                 => seen
      case next :: rest if seen.contains(next) => loop(rest, seen)
      case next :: rest                        =>
        loop(direct.getOrElse(next, Nil) ++ rest, seen + next)
    }
  (loop(direct.getOrElse(id, Nil), Set.empty) - id).toList.sorted
}

/** The `sbt` launcher to shell out to at lock time. `SCALA_CLI_NIX_SBT` is set
  * by the Nix wrapper; the PATH fallback keeps the CLI usable outside Nix.
  *
  * This is only ever the *lock-time* sbt, which has network access and simply
  * bootstraps whatever `project/build.properties` asks for. The sbt that runs
  * inside the sandbox is the locked `sbt-launch.jar` instead — see
  * `SbtToolchainLock`.
  */
private def sbtCommand: String =
  sys.env.getOrElse("SCALA_CLI_NIX_SBT", "sbt")

private def extractSentinel(
    out: String,
    begin: String,
    end: String,
    what: String
): IO[String] = {
  val beginIdx = out.indexOf(begin)
  val endIdx = out.indexOf(end)
  if (beginIdx < 0 || endIdx < 0)
    IO.raiseError(
      new RuntimeException(
        s"sbt output did not contain the $what sentinels. Output:\n$out"
      )
    )
  else IO.pure(out.substring(beginIdx + begin.length, endIdx).trim)
}

/** Run the manifest task, returning the parsed build description.
  *
  * One sbt startup and one injected file. Reading the plugins from the main
  * build (see `SbtManifestSbt`) is what keeps it to one: the obvious route,
  * `reload plugins` / `reload return` around a task defined in `project/`, only
  * works on sbt 1 — sbt 2 removed those commands and rejects the command line
  * with "Expected end of input".
  */
private def runSbtManifest(
    projectDir: Path,
    scanKeys: List[String]
): IO[SbtManifest] = {
  val manifestSbt = projectDir / "scn-manifest.sbt"
  val runSbt =
    ProcessBuilder(
      sbtCommand,
      // `--server` forces the in-process JVM sbt instead of the native thin
      // client. For sbt 2 the launcher defaults to the client, which talks to
      // a persistent background server — and a server started before we wrote
      // `scn-manifest.sbt` serves its already-loaded build definition, so the
      // task simply isn't there: `Not a valid key: scnManifest`. It also means
      // we never attach to (or disturb) a developer's running sbt session.
      List("--server", "-no-colors", "-batch", "scnManifest")
    )
      .withWorkingDirectory(projectDir)
      .spawn[IO]
      .use { proc =>
        val stdout = proc.stdout.through(fs2.text.utf8.decode).compile.string
        val stderr = proc.stderr.through(fs2.io.stderr[IO]).compile.drain
        (stdout, stderr).parTupled.flatMap { (out, _) =>
          proc.exitValue.flatMap { code =>
            // sbt reports task and build-definition errors on *stdout*, which
            // we capture rather than forward. Replaying it into the failure
            // means a broken build definition says so instead of just
            // surfacing an exit code.
            IO.raiseError(
              new RuntimeException(s"sbt exited with code $code. Output:\n$out")
            ).whenA(code != 0)
              .as(out)
          }
        }
      }
  (writeFile(manifestSbt, sbtManifestSbt(scanKeys)) *> runSbt)
    .guarantee(Files[IO].deleteIfExists(manifestSbt).void)
    .flatMap { out =>
      extractSentinel(out, SbtManifestBegin, SbtManifestEnd, "manifest")
        .flatMap { payload =>
          IO.fromEither(
            parseJson(payload)
              .flatMap(_.as[SbtManifest])
              .leftMap(e =>
                new RuntimeException(
                  s"Failed to parse the sbt manifest: $e\n$payload"
                )
              )
          )
        }
    }
}

/** Coordinates whose resolution yields the Zinc `scalaInstance` for a given
  * Scala version — the compiler sbt will invoke. For Scala 3 that is
  * `scala3-compiler` plus `scaladoc` (sbt puts both on the instance's
  * classpath); for Scala 2 the single `scala-compiler` artifact pulls in what
  * it needs transitively.
  */
private def scalaInstanceDeps(scalaVersion: String): List[Dependency] =
  scalaVersion.takeWhile(_ != '.') match {
    case "3" =>
      List(
        Dependency.of("org.scala-lang", "scala3-compiler_3", scalaVersion),
        Dependency.of("org.scala-lang", "scaladoc_3", scalaVersion)
      )
    case "2" =>
      List(Dependency.of("org.scala-lang", "scala-compiler", scalaVersion))
    case other =>
      sys.error(s"scala-cli-nix: unsupported Scala major version '$other'")
  }

/** Compiler bridge coordinates. Scala 3 publishes a prebuilt bridge per
  * compiler version; Scala 2's bridge is published per *sbt* version and is
  * compiled by sbt on first use, which is why its sources have to be in the
  * offline cache too.
  */
private def compilerBridgeDep(
    scalaVersion: String,
    sbtVersion: String
): Dependency =
  scalaVersion.takeWhile(_ != '.') match {
    case "3" =>
      Dependency.of("org.scala-lang", "scala3-sbt-bridge", scalaVersion)
    case "2" =>
      val binaryVersion = scalaVersion.split('.').take(2).mkString(".")
      Dependency.of(
        "org.scala-sbt",
        s"compiler-bridge_$binaryVersion",
        sbtVersion
      )
    case other =>
      sys.error(s"scala-cli-nix: unsupported Scala major version '$other'")
  }

private def sortedEntries(entries: List[ArtifactEntry]): List[ArtifactEntry] =
  entries.distinctBy(_.url).sortBy(_.url)

/** Resolve a dependency set and hash it along with every POM the offline
  * resolver will want. Empty in, empty out — no pointless Coursier call.
  */
private def resolveAndHash(
    deps: List[Dependency]
)(using HashCache, Repos): IO[List[ArtifactEntry]] =
  if (deps.isEmpty) IO.pure(Nil)
  else fetchArtifacts(deps*).flatMap(collectEntries).map(sortedEntries)

/** Like [[resolveAndHash]], for `--scan-key` coordinates: the union of
  * resolving them all together and resolving each one on its own.
  *
  * A plugin resolves what a scanned key holds at task time, often each thing in
  * a resolution of its own (Scala.js's linker, apart from the project's
  * libraries). One joint resolution keeps only the highest version of a library
  * two coordinates share, so the lower one the other task asks for would be
  * missing from the sandbox. The joint resolution is kept too, for a plugin
  * that resolves a key's coordinates together.
  */
private def resolveEachAndHash(
    deps: List[Dependency]
)(using HashCache, Repos): IO[List[ArtifactEntry]] =
  if (deps.sizeIs <= 1) resolveAndHash(deps)
  else
    (fetchArtifacts(deps*), deps.parTraverseN(8)(dep => fetchArtifacts(dep)))
      .parMapN((joint, each) => (joint :: each).flatten.distinctBy(_._1.getUrl))
      .flatMap(collectEntries)
      .map(sortedEntries)

def computeSbtLock(
    manifest: SbtManifest,
    scanKeys: List[String]
)(using HashCache, Repos): IO[String] = {
  val directDeps =
    manifest.modules.map(m => m.id -> m.dependsOn).toMap
  // sbt's own Scala is in here alongside the modules': the launcher's `lib/`
  // holds sbt's Scala stack, and for sbt 2 that is a Scala *3* compiler whose
  // version need not match anything the project compiles with.
  val scalaVersions =
    (manifest.scalaBootVersion :: manifest.modules.map(
      _.scalaVersion
    )).distinct.sorted

  for {
    _ <- info(s"sbt version: ${C.bold}${manifest.sbtVersion}${C.reset}")
    _ <- info(
      s"sbt's own Scala (boot): ${C.bold}${manifest.scalaBootVersion}${C.reset}"
    )
    _ <- info(
      s"Scala version(s): ${C.bold}${scalaVersions.mkString(", ")}${C.reset}"
    )
    _ <- info(
      s"Modules: ${C.bold}${manifest.modules.map(_.id).mkString(", ")}${C.reset}"
    )
    _ <- manifest.modules.traverse_ { m =>
      val mc = m.mainClass.getOrElse("<none>")
      val deps =
        if (m.dependsOn.isEmpty) ""
        else s", dependsOn ${m.dependsOn.mkString("+")}"
      info(
        s"  ${C.bold}${m.id}${C.reset}: ${m.sources.size} sources, " +
          s"${m.dependencies.size} deps, main class $mc$deps"
      )
    }

    // --- Per-module dependency resolution ---
    // Each module resolves on its own: two modules can legitimately land on
    // different winners for the same library, and each needs its own winner in
    // the cache for sbt's offline update to succeed. Custom configurations
    // (e.g. `% Smithy4s`) resolve in separate passes so they cannot evict a
    // Compile dependency (or vice versa), then merge into the cache-only
    // `libraryDependencies` list.
    moduleLocks <- manifest.modules.traverse { m =>
      for {
        _ <- step(s"Resolving dependencies for ${m.id}...")
        mainEntries <- resolveAndHash(m.dependencies.map(_.toDependency))
        customEntries <- m.customDependencies.toList
          .sortBy(_._1)
          .flatTraverse { case (_, deps) =>
            resolveAndHash(deps.map(_.toDependency))
          }
        // The test scope compiles against the main scope too, so its cache
        // needs both resolutions.
        testEntries <- resolveAndHash(
          (m.dependencies ++ m.testDependencies).map(_.toDependency)
        )
        testLock = Option.when(m.testSources.nonEmpty)(
          SbtTestLock(
            sources = m.testSources,
            resourceDirs = m.testResourceDirs,
            libraryDependencies = testEntries
          )
        )
      } yield m.id -> SbtModuleLock(
        scalaVersion = m.scalaVersion,
        mainClass = m.mainClass,
        packageBin = m.packageBin,
        internalDependencies = transitiveInternalDeps(directDeps, m.id),
        libraryDependencies = sortedEntries(mainEntries ++ customEntries),
        test = testLock
      )
    }

    // --- sbt plugins (meta-build) ---
    // Lock resolved plugin jars directly from sbt's `pluginData.report`
    // (`ModuleReport.artifacts`) whenever they live under the Coursier cache:
    // this matches sbt's exact artifacts across all meta-build configurations
    // without redundant fetches, and preserves custom plugin resolvers, Ivy
    // layouts, classifiers, and per-configuration versions. Fall back to
    // per-configuration forced Coursier passes only for configurations that
    // contain uncached or POM-only modules.
    pluginModuleCount = manifest.pluginConfigs.flatten.map(_.dep).distinct.size
    _ <- info(
      s"Meta-build (plugin) modules: ${C.bold}$pluginModuleCount${C.reset}"
    )
    pluginEntries <- {
      if (manifest.pluginConfigs.isEmpty) IO.pure(List.empty[ArtifactEntry])
      else
        step("Locking sbt plugins...") *> {
          val sbtCacheRoot = manifest.coursierCache.map(Path(_))
          val cacheRoots = (sbtCacheRoot.toList :+ cachePath).distinct
          val primaryRoot = sbtCacheRoot.getOrElse(cachePath)
          val (directFiles, fallbackConfigs) = partitionPluginConfigs(
            manifest.pluginConfigs,
            cacheRoots,
            Some(Path(manifest.bootDirectory))
          )
          for {
            directEntries <-
              if (directFiles.isEmpty) IO.pure(Nil)
              else
                collectEntriesFromFiles(
                  directFiles,
                  primaryRoot,
                  keepDeclaredJars = false
                )
            fallbackEntries <-
              if (fallbackConfigs.isEmpty) IO.pure(Nil)
              else
                fallbackConfigs
                  .flatTraverse { case (uncovered, cfgDeps) =>
                    val forced =
                      cfgDeps.map(d => (d.groupId, d.artifactId, d.version))
                    fetchArtifactsForced(forced, uncovered.map(_.toDependency)*)
                  }
                  .map(_.distinctBy(_._1.getUrl))
                  .flatMap(collectEntries)
          } yield sortedEntries(directEntries ++ fallbackEntries)
        }
    }

    // --- --scan-key coordinates: resolved by a plugin at task time ---
    extraEntries <- {
      if (manifest.extraDependencies.isEmpty) IO.pure(List.empty[ArtifactEntry])
      else
        step(
          s"Resolving scanned keys (${scanKeys.mkString(", ")}): ${manifest.extraDependencies.distinct.size} coordinates..."
        ) *> resolveEachAndHash(
          manifest.extraDependencies.distinct.map(_.toDependency)
        )
    }

    // --- sbt launcher JAR, exec'd directly inside the sandbox ---
    _ <- step(s"Resolving sbt launcher (sbt ${manifest.sbtVersion})...")
    launcherArtifacts <- fetchArtifacts(
      Dependency.of("org.scala-sbt", "sbt-launch", manifest.sbtVersion)
    )
    launcherJarArtifact = launcherArtifacts
      .find(_._1.getUrl.endsWith(s"sbt-launch-${manifest.sbtVersion}.jar"))
      .getOrElse(
        sys.error(
          s"scala-cli-nix: org.scala-sbt:sbt-launch:${manifest.sbtVersion} did not resolve a jar"
        )
      )

    // --- sbt's own boot classpath ---
    _ <- step(s"Resolving sbt boot artifacts (sbt ${manifest.sbtVersion})...")
    bootArtifacts <- fetchArtifacts(
      Dependency.of("org.scala-sbt", "sbt", manifest.sbtVersion)
    )
    _ <- info(
      s"sbt boot: ${C.bold}${bootArtifacts.size}${C.reset} artifacts (resolved)"
    )

    _ <- step("Resolving scalaInstance(s)...")
    scalaInstanceEntries <- resolveAndHash(
      scalaVersions.flatMap(scalaInstanceDeps)
    )

    _ <- step("Resolving compiler bridge(s)...")
    bridgeEntries <- resolveAndHash(
      scalaVersions.map(compilerBridgeDep(_, manifest.sbtVersion))
    )

    _ <- step("Hashing sbt launcher...")
    launcherEntry <- {
      val (artifact, file) = launcherJarArtifact
      sha256Base64(Path.fromNioPath(file.toPath))
        .map(h => ArtifactEntry(artifact.getUrl, h))
    }

    _ <- step("Hashing sbt boot Coursier cache (full transitive)...")
    bootCacheEntries <- collectEntries(bootArtifacts)

    // Recover each boot file's origin by content hash. The launcher renames
    // files on its way into the boot directory (sbt 1's `scala-library.jar` is
    // `scala-library-<v>.jar` from Maven), so the name tells us nothing, but
    // the bytes are untouched.
    _ <- step("Matching sbt boot files to resolved artifacts...")
    bootFileEntries <- {
      val hashToUrl =
        (bootCacheEntries ++ scalaInstanceEntries ++ bridgeEntries)
          .map(e => e.sha256 -> e.url)
          .toMap
      val bootRoot = Path(manifest.bootDirectory)
      manifest.bootFiles.sorted.traverse { rel =>
        sha256Base64(bootRoot / rel).map { hash =>
          hashToUrl.get(hash) match {
            case Some(url) => SbtBootFile(rel, url, hash)
            case None      =>
              // Leaving a boot file out would surface in the sandbox as
              // sbt#4955 or a NoClassDefFoundError, a long way from the cause.
              sys.error(
                s"scala-cli-nix: boot file '$rel' under ${manifest.bootDirectory} " +
                  "does not match any resolved artifact, so there is no URL to " +
                  "fetch it from in the sandbox. This usually means sbt's boot " +
                  "directory holds something the `org.scala-sbt:sbt` / " +
                  "scalaInstance resolutions don't cover; please report it."
              )
          }
        }
      }
    }

    lockFile = SbtLockFile(
      version = 9,
      kind = "sbt",
      sources = manifest.modules.flatMap(_.sources).distinct.sorted,
      resourceDirs = manifest.modules.flatMap(_.resourceDirs).distinct.sorted,
      modules = moduleLocks.toMap,
      pluginDependencies = pluginEntries,
      scanKeys = scanKeys,
      extraDependencies = extraEntries,
      sbt = SbtToolchainLock(
        sbtVersion = manifest.sbtVersion,
        scalaBootVersion = manifest.scalaBootVersion,
        launcherJar = launcherEntry,
        bootFiles = bootFileEntries,
        bootCoursierCache = sortedEntries(bootCacheEntries),
        scalaInstance = scalaInstanceEntries,
        compilerBridge = bridgeEntries
      )
    )
  } yield lockfilePrinter.print(lockFile.asJson) + "\n"
}

def lockSbt(opts: LockSbtOptions): IO[ExitCode] = withHashCache {
  given Repos = Repos(opts.repository.distinct, opts.noDefaultRepositories)
  for {
    cwd <- Files[IO].currentWorkingDirectory
    lockfilePath = opts.output match {
      case Some(out) =>
        val p = Path(out)
        if (p.isAbsolute) p else cwd / p
      case None => cwd / "scala.lock.json"
    }
    existing <- Files[IO]
      .exists(lockfilePath)
      .ifM(readFile(lockfilePath), IO.pure(""))
    persistedScanKeys = parseJson(existing).toOption
      .flatMap(_.hcursor.get[List[String]]("scanKeys").toOption)
      .getOrElse(Nil)
    code <- resolveScanKeys(
      opts.scanKey,
      opts.clearScanKeys,
      persistedScanKeys
    ) match {
      case Left(msg)       => error(msg).as(ExitCode.Error)
      case Right(scanKeys) =>
        for {
          _ <- info(
            s"Scanning keys: ${C.bold}${scanKeys.mkString(", ")}${C.reset}"
          ).whenA(scanKeys.nonEmpty)
          _ <- step("Reading the sbt build...")
          manifest <- runSbtManifest(cwd, scanKeys)
          content <- computeSbtLock(manifest, scanKeys)
          _ <-
            if (existing == content) info("Lock is up to date.")
            else
              step("Writing lockfile...") *>
                writeFile(lockfilePath, content) *>
                success(s"Wrote ${C.bold}${lockfilePath.fileName}${C.reset}")
        } yield ExitCode.Success
    }
  } yield code
}

// --- Main ---

/** Run an `IO[ExitCode]` and exit the JVM with the resulting code. We bridge
  * here because case-app's `Command.run` is sync and `Unit`-returning, while
  * our commands are written as `IO`. Any uncaught error short-circuits to a
  * non-zero exit.
  *
  * A single Ember HTTP client is built here and made available as a contextual
  * `Client[IO]` to the program — commands that don't hit the network simply
  * never touch it; the connection pool is torn down on exit either way.
  */
private def runIO(program: Client[IO] ?=> IO[ExitCode]): Unit = {
  val resource = EmberClientBuilder.default[IO].build
  val code = resource.use(client => program(using client)).unsafeRunSync()
  if (code != ExitCode.Success) sys.exit(code.code)
}

object ScalaCliNix extends CommandsEntryPoint {
  override def progName: String = "scala-cli-nix"
  override def description: String = "Nix packaging for scala-cli apps"
  override def commands: Seq[Command[?]] =
    Seq(
      InitCommand,
      LockCommand,
      LockSbtCommand,
      LockCoordsCommand,
      DedupCacheCommand
    )
  override def enableCompleteCommand: Boolean = true
  override def enableCompletionsCommand: Boolean = true

  private object InitCommand extends Command[InitOptions] {
    override def name: String = "init"
    override def run(options: InitOptions, args: RemainingArgs): Unit =
      runIO(init(args.remaining.toList, options))
  }

  private object LockCommand extends Command[LockOptions] {
    override def name: String = "lock"
    override def run(options: LockOptions, args: RemainingArgs): Unit =
      runIO(lock(args.remaining.toList, options.src))
  }

  private object LockSbtCommand extends Command[LockSbtOptions] {
    override def name: String = "lock-sbt"
    override def run(options: LockSbtOptions, args: RemainingArgs): Unit =
      runIO(lockSbt(options))
  }

  private object LockCoordsCommand extends Command[LockCoordsOptions] {
    override def name: String = "lock-coords"
    override def run(options: LockCoordsOptions, args: RemainingArgs): Unit = {
      val positional = args.remaining.toList
      val appName = positional match {
        case Nil        => None
        case one :: Nil => Some(one)
        case many       =>
          throw new RuntimeException(
            s"lock-coords takes at most one positional app name; got ${many.mkString(", ")}"
          )
      }
      runIO(lockCoords(options, appName))
    }
  }

  private object DedupCacheCommand extends Command[DedupCacheOptions] {
    override def name: String = "dedup-cache"
    override def run(options: DedupCacheOptions, args: RemainingArgs): Unit =
      runIO(dedupCache(options))
  }
}
