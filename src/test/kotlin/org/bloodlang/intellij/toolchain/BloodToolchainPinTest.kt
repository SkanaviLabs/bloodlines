// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.util.io.FileUtil
import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path

/** The expectations about workspaces were checked against the launcher of Blood 0.0.22. */
class BloodToolchainPinTest : TestCase() {

    private lateinit var root: Path

    override fun setUp() {
        super.setUp()
        root = FileUtil.createTempDirectory("blood-pin", null).toPath().toRealPath()
    }

    override fun tearDown() {
        FileUtil.delete(root.toFile())
        super.tearDown()
    }

    fun testNothingFound() {
        assertNull(BloodToolchainPin.find(root))
        write("package.blood", """Package { name: "app" }""")
        assertNull(BloodToolchainPin.find(root))
    }

    fun testPackageIsSearchedUpward() {
        val manifest = write("package.blood", "Package {\n    name: \"app\",\n    toolchain: \"0.0.21\",\n}\n")
        val directory = Files.createDirectories(root.resolve("src/deep"))
        assertEquals(BloodToolchainPin.Pin("0.0.21", manifest), BloodToolchainPin.find(directory))
        assertEquals(BloodToolchainPin.Pin("0.0.21", manifest), BloodToolchainPin.find(root))
    }

    fun testNearestPackageDecidesAlone() {
        write("package.blood", """Package { toolchain: "0.0.21" }""")
        write("inner/package.blood", """Package { name: "inner" }""")
        assertNull(BloodToolchainPin.find(root.resolve("inner")))
    }

    fun testCommentsAndNestedFieldsAreIgnored() {
        val manifest = write(
            "package.blood",
            """
            // toolchain: "0.0.1"
            Package {
                description: "toolchain: \"0.0.2\"",
                deps: [Dep { name: "x", toolchain: "0.0.3" }],
                /// toolchain: "0.0.4"
                toolchain: "0.0.5",
            }
            """,
        )
        assertEquals(BloodToolchainPin.Pin("0.0.5", manifest), BloodToolchainPin.find(root))
        write("package.blood", """Package { deps: [Dep { toolchain: "0.0.3" }] } // toolchain: "0.0.1" """)
        assertNull(BloodToolchainPin.find(root))
    }

    fun testRawString() {
        write("package.blood", """Package { toolchain: r"0.0.21" }""")
        assertEquals("0.0.21", BloodToolchainPin.find(root)?.version)
        write("package.blood", """Package { toolchain: r#"0.0.22"# }""")
        assertEquals("0.0.22", BloodToolchainPin.find(root)?.version)
    }

    fun testWorkspaceWinsOverMember() {
        write("libs/m/package.blood", """Package { toolchain: "0.0.20" }""")
        val member = root.resolve("libs/m")
        for (members in listOf("\"libs/m\"", "\"./libs/m/\"", "\"other\", \"libs/*\"", "\"libs/**\"")) {
            val manifest = write("workspace.blood", "Workspace { members: [$members], toolchain: \"0.0.21\" }")
            assertEquals(members, BloodToolchainPin.Pin("0.0.21", manifest), BloodToolchainPin.find(member))
        }
        // The launcher refuses a pin in a member, so it does not count either.
        write("workspace.blood", """Workspace { members: ["libs/m"] }""")
        assertNull(BloodToolchainPin.find(member))
    }

    fun testWorkspaceWinsWithoutPackage() {
        val manifest = write("workspace.blood", """Workspace { members: [], toolchain: "0.0.21" }""")
        val directory = Files.createDirectories(root.resolve("plain/deep"))
        assertEquals(BloodToolchainPin.Pin("0.0.21", manifest), BloodToolchainPin.find(directory))
    }

    fun testPackageOutsideWorkspaceMembersKeepsItsPin() {
        val manifest = write("libs/m/package.blood", """Package { toolchain: "0.0.20" }""")
        for (members in listOf("", "\"libs\"", "\"*\"", "\"[\"")) {
            write("workspace.blood", "Workspace { members: [$members], toolchain: \"0.0.21\" }")
            assertEquals(members, BloodToolchainPin.Pin("0.0.20", manifest), BloodToolchainPin.find(root.resolve("libs/m")))
        }
    }

    fun testBrokenManifest() {
        write("package.blood", "Package { toolchain: ")
        assertNull(BloodToolchainPin.find(root))
        Files.write(root.resolve("package.blood"), byteArrayOf(-1, -2, 0))
        assertNull(BloodToolchainPin.find(root))
    }

    private fun write(path: String, text: String): Path {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }
}
