/*
 * Based on the Network proxy patch.
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/1823
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package com.n2k02.patches.ytmvpn

import app.morphe.patcher.Fingerprint

internal const val CRONET_BUILDER_CLASS = "Lorg/chromium/net/CronetEngine\$Builder;"
private const val PROXY_CLASS = "Lorg/chromium/net/Proxy;"
private const val PROXY_OPTIONS_CLASS = "Lorg/chromium/net/ProxyOptions;"

internal object BuildExperimentalFingerprint : Fingerprint(
    definingClass = CRONET_BUILDER_CLASS,
    name = "buildExperimental",
    returnType = "Lorg/chromium/net/ExperimentalCronetEngine;",
    parameters = emptyList()
)

internal object SetProxyOptionsFingerprint : Fingerprint(
    definingClass = CRONET_BUILDER_CLASS,
    name = "setProxyOptions",
    returnType = CRONET_BUILDER_CLASS,
    parameters = listOf(PROXY_OPTIONS_CLASS)
)

internal object CreateHttpProxyFingerprint : Fingerprint(
    definingClass = PROXY_CLASS,
    name = "createHttpProxy",
    returnType = PROXY_CLASS,
    parameters = listOf(
        "I",
        "Ljava/lang/String;",
        "I",
        "Ljava/util/concurrent/Executor;",
        "Lorg/chromium/net/Proxy\$HttpConnectCallback;"
    )
)

internal object FromProxyListFingerprint : Fingerprint(
    definingClass = PROXY_OPTIONS_CLASS,
    name = "fromProxyList",
    returnType = PROXY_OPTIONS_CLASS,
    parameters = listOf("Ljava/util/List;")
)

/** Of older versions, with a parameter for connecting directly when the proxy fails. */
internal object FromProxyListWithFallbackFingerprint : Fingerprint(
    definingClass = PROXY_OPTIONS_CLASS,
    name = "fromProxyList",
    returnType = PROXY_OPTIONS_CLASS,
    parameters = listOf("Ljava/util/List;", "I")
)
