import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.10"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.swaylet"
version = "1.0.1"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

val localIdeaDir = providers.gradleProperty("localIdeaPath")
    .orElse("C:\\Program Files\\JetBrains\\IntelliJ IDEA")
    .map { File(it) }
    .get()
val useLocalIdea = providers.gradleProperty("useLocalIdea").orElse("true").get().toBoolean() && localIdeaDir.isDirectory

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        if (useLocalIdea) {
            local(localIdeaDir)
        } else {
            intellijIdeaCommunity("2024.3.5")
        }
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.swaylet.modernsvnlog"
        name = "Modern SVN Log"
        version = project.version.toString()
        description = """
            <p>A modern, Git-Log-style Subversion (SVN) history viewer for JetBrains IDEs.</p>
            <h3>Key Features</h3>
            <ul>
                <li><b>Modern Filter Bar</b>: Instant local-cached filtering by commit message, revision number, regular expression, match case, SVN module, branch/URL, multi-select authors, date range, and sub-path.</li>
                <li><b>Visual Timeline and Structural Badges</b>: Clean timeline graph with accurate <code>Branch</code>, <code>Merge</code>, and <code>Tag</code> badges derived strictly from SVN metadata, plus live search-match highlighting.</li>
                <li><b>Multi-Module Auto-Discovery and Fast Search</b>: Automatically discovers single-module and deeply nested multi-module <code>.svn</code> working copies with instant multi-keyword search for modules and branches.</li>
                <li><b>Compact File Tree and Native Diff</b>: Toggle between compact folder tree and flat list; inspect single files, full commits, cross-branch local comparisons, or compare any two revisions in the native IntelliJ Diff viewer.</li>
                <li><b>Precise File History and Multi-Tab</b>: Open complete server-side history (with peg revision support) for any file or directory via context menu and keep multiple independent log tabs.</li>
                <li><b>Bilingual UI</b>: Automatically adapts to English and Simplified Chinese, with custom Light and Dark icons.</li>
            </ul>
            <p><i>Requires a command-line <code>svn</code> client installed on your system (e.g. TortoiseSVN with command line client tools, Homebrew subversion, or system package).</i></p>
        """.trimIndent()
        changeNotes = """
            <h3>1.0.1</h3>
            <ul>
                <li>Fixed HTML entity rendering in plugin description and change notes inside IntelliJ IDEA Plugin Manager.</li>
            </ul>
            <h3>1.0.0</h3>
            <ul>
                <li>Initial JetBrains Marketplace release supporting IntelliJ Platform 2024.3+.</li>
                <li>Modern SVN Log tool window with visual timeline graph, metadata-driven Branch/Merge/Tag badges, and live search highlighting.</li>
                <li>Instant local-cached filtering by commit message, revision, regex, SVN module, searchable branch/URL switcher, authors, date range, and sub-path.</li>
                <li>Compact changed-files tree view, full-row click/context menu, cross-branch local working copy diff, Compare Two Revisions (svn diff --summarize), and precise peg-revision file history.</li>
                <li>English and Simplified Chinese localization with custom Light and Dark icons.</li>
            </ul>
        """.trimIndent()
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
        vendor {
            name = "Swaylet"
            email = "287941027+Swaylet@users.noreply.github.com"
            url = "https://github.com/Swaylet/modern-svn-log"
        }
    }

    pluginVerification {
        ides {
            current()
        }
    }

    buildSearchableOptions = false
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

afterEvaluate {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
            freeCompilerArgs.add("-jvm-default=no-compatibility")
        }
    }
}
