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
    @ValueSource(strings = ["CS01", "RDAM 123", "a:b|c@d.e", ""])
    fun `should not flag an identity of printable characters`(identity: String) {
        expectThat(identity.hasForbiddenIdentityCharacter()).isFalse()
    }
}
