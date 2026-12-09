package com.lab.ringcollect.core.db.security

/** Exact compatibility identifiers; only the explicit reassociation path can read this store. */
internal object ReferenceLegacyIdentifiers {
    const val preferences = "oura_pairing"
    const val identityPrefix = "oura:"
    const val wrappingKeyAlias = "oura-pairing-key-encryption"
}
