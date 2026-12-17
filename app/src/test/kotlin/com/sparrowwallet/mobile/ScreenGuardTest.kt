package com.sparrowwallet.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Seed words and wallet passwords are kept out of screenshots and recordings; nothing else is. */
class ScreenGuardTest {
    @Test fun theWindowIsSecureWhileAnySecretIsShownAndNotAfter() {
        val calls = mutableListOf<Boolean>()
        val guard = ScreenGuard { calls += it }
        guard.enter()
        assertEquals(listOf(true), calls)
        guard.enter()
        guard.leave()
        assertEquals(listOf(true), calls, "one of two secrets left the screen, the other is still shown")
        guard.leave()
        assertEquals(listOf(true, false), calls)
    }

    @Test fun aLeaveWithNothingShownChangesNothing() {
        val calls = mutableListOf<Boolean>()
        val guard = ScreenGuard { calls += it }
        guard.leave()
        assertEquals(emptyList(), calls)
        guard.enter()
        assertEquals(listOf(true), calls)
    }

    /** Every function that shows a password field, a seed field or seed words must mark it, or a new screen slips through. */
    @Test fun everyPasswordAndSeedFieldIsMarked() {
        val unmarked = mutableListOf<String>()
        var seen = 0
        for(file in File("src/main/kotlin/com/sparrowwallet/mobile").listFiles { f -> f.extension == "kt" }!!.sortedBy { it.name }) {
            val lines = file.readLines()
            lines.forEachIndexed { index, line ->
                if(SECRET_MARKS.none { it in line } || NOT_A_WALLET_SECRET.any { it in lines.subList(maxOf(0, index - 3), index + 1).joinToString("\n") }) return@forEachIndexed
                seen++
                val start = (index downTo 0).firstOrNull { TOP_LEVEL_FUN.containsMatchIn(lines[it]) } ?: 0
                val end = (index until lines.size).firstOrNull { lines[it] == "}" } ?: lines.lastIndex
                if(lines.subList(start, end + 1).none { "SecretOnScreen()" in it }) unmarked += "${file.name}:${index + 1}"
            }
        }
        assertTrue(seen >= 12, "the scan found only $seen password and seed fields, so it no longer reads the screens")
        assertEquals(emptyList(), unmarked, "shown without SecretOnScreen()")
    }

    /** A dialog is its own window: it has to be secure itself, the activity's flag does not reach it in time. */
    @Test fun aPasswordDialogIsItselfSecure() {
        for(name in listOf("PasswordPrompt.kt", "MainActivity.kt")) {
            val lines = File("src/main/kotlin/com/sparrowwallet/mobile/$name").readLines()
            lines.forEachIndexed { index, line ->
                if("AlertDialog(" !in line) return@forEachIndexed
                // the call ends at the closing bracket indented as its first line is
                val closing = line.takeWhile { it == ' ' } + ")"
                val end = (index until lines.size).firstOrNull { lines[it] == closing } ?: lines.lastIndex
                val body = lines.subList(index, end + 1).joinToString("\n")
                if("PasswordVisualTransformation()" in body) {
                    assertTrue("SecureFlagPolicy.SecureOn" in body, "$name:${index + 1} asks for a password in a dialog that is not secure")
                }
            }
        }
    }

    @Test fun theActivityGivesItsGuardToTheScreens() {
        val source = File("src/main/kotlin/com/sparrowwallet/mobile/MainActivity.kt").readText()
        val onCreate = source.substringAfter("override fun onCreate").substringBefore("internal sealed interface Screen")
        assertTrue("FLAG_SECURE" in onCreate, "onCreate never sets the window's secure flag")
        assertTrue("LocalScreenGuard provides" in onCreate, "the screens are not given the activity's guard")
    }

    private companion object {
        val SECRET_MARKS = listOf("PasswordVisualTransformation()", "keyboardOptions = SeedKeyboard", "Text(phrase", "Text(shown.mnemonic")
        /** A stack server's access key is masked like a password but is not the wallet's: the Server screen stays capturable. */
        val NOT_A_WALLET_SECRET = listOf("Access key")
        val TOP_LEVEL_FUN = Regex("^(private |internal |public )?fun ")
    }
}
