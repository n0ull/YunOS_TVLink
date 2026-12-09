package app.tvlink.app

import app.tvlink.link.CloseReport as LinkCloseReport
import app.tvlink.link.ConnectionPorts as LinkConnectionPorts
import app.tvlink.link.DiscoveryHandle as LinkDiscoveryHandle
import app.tvlink.link.DiscoveryInput as LinkDiscoveryInput
import app.tvlink.link.MonotonicClock as LinkMonotonicClock
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst

/**
 * Assembly mapping between this module's pure-Kotlin contract types (Contract.kt) and
 * DeviceLink's internal mirror types. Only AppControl's wiring uses these adapters;
 * connection slots, routing, discovery and deadline arithmetic stay owned by DeviceLink.
 */
internal fun PlatformServices.linkClock(): LinkMonotonicClock {
    val appClock = clock
    return object : LinkMonotonicClock {
        override fun nowMillis(): Long = appClock.nowMillis()

        override suspend fun sleep(millis: Long) = appClock.sleep(millis)
    }
}

/** Fills protocol-default ports for the public 0 placeholders; per-target overrides pass through. */
internal fun PlatformServices.linkPorts(): LinkConnectionPorts {
    val appPorts = ports
    return LinkConnectionPorts(
        idc = appPorts.idc.takeIf { it != 0 } ?: IdcConst.TCP_PORT,
        idcDetect = appPorts.idcDetect.takeIf { it != 0 } ?: IdcConst.TCP_PORT_DETECT,
        ib = appPorts.ib.takeIf { it != 0 } ?: IbConst.PORT,
        idcPortFor = appPorts.idcPortFor,
        ibPortFor = appPorts.ibPortFor,
        castPort = appPorts.castPort,
        castPortFor = appPorts.castPortFor,
    )
}

internal fun PlatformServices.linkDiscoveryInput(): LinkDiscoveryInput? {
    val appInput = discoveryInput ?: return null
    return object : LinkDiscoveryInput {
        override fun start(
            onCandidate: (app.tvlink.link.RawCandidate) -> Unit,
            onMdnsFailed: () -> Unit,
            onFinished: () -> Unit,
        ): LinkDiscoveryHandle {
            val handle =
                appInput.start(
                    onCandidate = { raw -> onCandidate(raw.toLinkCandidate()) },
                    onMdnsFailed = onMdnsFailed,
                    onFinished = onFinished,
                )
            return object : LinkDiscoveryHandle {
                override fun stop() = handle.stop()

                override fun awaitStopped(timeoutMs: Long): Boolean = handle.awaitStopped(timeoutMs)
            }
        }
    }
}

internal fun WifiObservation.toLinkObservation(): app.tvlink.link.WifiObservation =
    when (this) {
        is WifiObservation.Available -> {
            app.tvlink.link.WifiObservation.Available(
                networkId,
                app.tvlink.link.WifiIdentity(identity.address, identity.prefixLength, identity.ssid),
            )
        }

        is WifiObservation.Lost -> {
            app.tvlink.link.WifiObservation
                .Lost(networkId)
        }
    }

internal fun RawCandidate.toLinkCandidate(): app.tvlink.link.RawCandidate =
    app.tvlink.link.RawCandidate(
        ip = ip,
        name = name,
        model = model,
        mac = mac,
        uuid = uuid,
        projectionPort = projectionPort,
        source =
            when (source) {
                DiscoveredSource.MDNS -> {
                    app.tvlink.link.DiscoveredSource.MDNS
                }

                DiscoveredSource.SCAN -> {
                    app.tvlink.link.DiscoveredSource.SCAN
                }

                DiscoveredSource.IB_SCAN -> {
                    app.tvlink.link.DiscoveredSource.IB_SCAN
                }
            },
        ibVersion = ibVersion,
        originKey = originKey,
    )

internal fun LinkCloseReport.toAppCloseReport(): CloseReport =
    CloseReport(
        closed = closed,
        failedOwner = failedOwner,
        unsettled = unsettled,
        items =
            if (failedOwner != null || !closed) {
                listOf(CloseItem(owner = failedOwner ?: "Unknown", closed = closed, unsettled = unsettled))
            } else {
                emptyList()
            },
    )
