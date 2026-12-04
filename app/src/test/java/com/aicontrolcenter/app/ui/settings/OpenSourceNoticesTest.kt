package com.aicontrolcenter.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Settings › About › Open-source notices lists every licence file the engine module ships, each with its full text. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OpenSourceNoticesTest {
    @Test
    fun `every licence file of the engine is listed by a plain name with its whole text`() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        val notices = OpenSourceNotices.load(assets)
        val expected = listOf(
            "android-ndk-llvm-NOTICE.txt", "cpp-httplib-LICENSE.txt", "hash-rotate-bits-LICENSE.txt", "hash-sha256-LICENSE.txt",
            "hash-xxhash-LICENSE.txt", "kleidiai-Apache-2.0.txt", "kleidiai-BSD-3-Clause.txt", "llama.cpp-LICENSE.txt",
            "nlohmann-json-LICENSE.txt",
        )
        assertEquals(expected, notices.map { it.fileName })
        assertTrue(notices.all { it.text.isNotBlank() })
        val llama = notices.single { it.title == "llama.cpp" }
        assertTrue("MIT License" in llama.text, llama.text.take(80))
    }

    @Test
    fun `a file's title drops the extension and the word every file has`() {
        assertEquals("llama.cpp", OpenSourceNotices.titleOf("llama.cpp-LICENSE.txt"))
        assertEquals("android-ndk-llvm", OpenSourceNotices.titleOf("android-ndk-llvm-NOTICE.txt"))
        assertEquals("kleidiai-Apache-2.0", OpenSourceNotices.titleOf("kleidiai-Apache-2.0.txt"))
    }
}
