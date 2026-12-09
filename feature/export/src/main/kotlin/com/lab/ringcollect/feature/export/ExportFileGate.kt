package com.lab.ringcollect.feature.export

import kotlinx.coroutines.sync.Mutex

/** Serializes export publication and startup recovery within the app process. */
internal object ExportFileGate {
    val mutex = Mutex()
}
