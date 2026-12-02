package com.izivia.ocpp.utils

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import strikt.api.expectThat
import strikt.assertions.isFalse
import strikt.assertions.isTrue

class StationIdentityTest {

    @ParameterizedTest
    @ValueSource(strings = ["CS\r01", "CS\n01", "CS\u000001", "CS\u007F01", "CS\u008501", "CS\u202801", "CS\u202901"])
    fun `should flag an identity holding a control character or a line separator`(identity: String) {
        expectThat(identity.hasForbiddenIdentityCharacter()).isTrue()
    }

    @ParameterizedTest
    // U+202E (right-to-left override), U+200B (zero width space), U+FEFF (BOM), U+E0001 (language tag, a pair)
    @ValueSource(strings = ["CS\u202E01", "CS\u200B01", "CS\uFEFF01", "CS\uDB40\uDC0101"])
    fun `should flag an identity holding a unicode format character`(identity: String) {
        expectThat(identity.hasForbiddenIdentityCharacter()).isTrue()
    }

    @ParameterizedTest
    // U+1F600 is a supplementary character that is not a format character
    @ValueSource(strings = ["CS01", "RDAM 123", "a:b|c@d.e", "CS\uD83D\uDE0001", ""])
    fun `should not flag an identity of printable characters`(identity: String) {
        expectThat(identity.hasForbiddenIdentityCharacter()).isFalse()
    }
}
