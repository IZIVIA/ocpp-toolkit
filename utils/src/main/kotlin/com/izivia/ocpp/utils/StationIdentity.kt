package com.izivia.ocpp.utils

/**
 * Whether this charging station identity holds a character that no OCPP identity may contain: an ISO control
 * character (C0, DEL, C1), a Unicode line or paragraph separator (U+2028, U+2029) or a Unicode format character
 * (category Cf, such as U+202E or U+200B, including those outside the Basic Multilingual Plane).
 *
 * OCPP 2.0.1 and 2.1 type the identity as `identifierString` (Part 4 §3.1.1), whose character set (Part 2 §2.1.4)
 * excludes them. OCPP 1.x states no character set, so the toolkit refuses only these characters, which no identity
 * holds legitimately once percent-decoded from the URL.
 */
fun String.hasForbiddenIdentityCharacter(): Boolean =
    codePoints().anyMatch(::isUnsafeForLog)
