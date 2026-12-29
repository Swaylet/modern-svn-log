import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.10"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.swaylet"
version = "1.0.0"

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
                <li><b>Modern Filter Bar</b>: Instant local-cached filtering by text, revision number, regular expression, match case, branch/URL, multi-select authors, date range, and path.</li>
                <li><b>Visual Timeline &amp; Badges</b>: Clean timeline graph with distinct merge and tag badges plus live search-match highlighting.</li>
                <li><b>Multi-Module Auto-Discovery</b>: Automatically finds single-module and deeply nested multi-module <code>.svn</code> working copies.</li>
                <li><b>Compact File Tree &amp; Native Diff</b>: Toggle between compact folder tree and flat list; inspect single files, full commits, or compare any two revisions in the native IntelliJ Diff viewer.</li>
                <li><b>Precise File History &amp; Multi-Tab</b>: Open complete server-side history for any file or directory via context menu and keep multiple independent log tabs.</li>
                <li><b>Bilingual UI</b>: Automatically adapts to English and Simplified Chinese.</li>
            </ul>
            <p><i>Requires a command-line <code>svn</code> client installed on your system (e.g. TortoiseSVN with command line client tools, Homebrew subversion, or system package).</i></p>
        """.trimIndent()
        changeNotes = """
            <h3>1.0.0</h3>
            <ul>
                <li>Initial JetBrains Marketplace release supporting IntelliJ Platform 2024.3+.</li>
                <li>Added modern SVN Log tool window with timeline graph, merge/tag badges, and search highlighting.</li>
                <li>Added instant local-cached filtering by text/regex/revision, branch, author, date, and path.</li>
                <li>Added compact changed-files tree view, Compare Two Revisions (svn diff --summarize), and precise single-file history.</li>
                <li>Added English and Simplified Chinese localization and light/dark plugin icons.</li>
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
            if (useLocalIdea) {
                local(localIdeaDir)
            } else {
                recommended()
            }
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
            freeCompilerArgs.add("-Xjvm-default=all")
        }
    }
}
