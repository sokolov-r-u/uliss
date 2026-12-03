package io.uliss.note_service.eval.util

import java.security.MessageDigest
import java.util.HexFormat

fun fingerprint(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
