package app.tvlink.acceptance

import app.tvlink.app.DiscoveredSource
import app.tvlink.app.DiscoveryHandle
import app.tvlink.app.DiscoveryInput
import app.tvlink.app.RawCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Scripted discovery input over the fake LAN, implementing the same interface as the
 * real socket discovery. Reachability flags on each host play the role of probe
 * outcomes, and each source populates only the fields that source carries on a real TV
 * (mDNS: name + MAC; IDC detect: name + model; IB scan: formatted IB version only).
 */
class LanDiscoveryInput(
    private val lan: Lan,
    dispatcher: CoroutineDispatcher,
    private val finishGate: () -> CompletableDeferred<Unit>? = { null },
) : DiscoveryInput {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    override fun start(
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
        onFinished: () -> Unit,
    ): DiscoveryHandle {
        lateinit var job: Job
        job =
            scope.launch {
                if (!lan.mdnsResponds) onMdnsFailed()
                for (host in lan.hosts.toList()) {
                    classify(host)?.let { source ->
                        if (job.isActive) {
                            onCandidate(candidateFor(host, source))
                        }
                    }
                }
                finishGate()?.await()
                if (job.isActive) onFinished()
            }
        return DiscoveryHandle { job.cancel() }
    }

    private fun candidateFor(
        host: Host,
        source: DiscoveredSource,
    ): RawCandidate =
        when (source) {
            DiscoveredSource.MDNS -> {
                RawCandidate(
                    ip = host.ip,
                    name = host.name,
                    mac = host.mac,
                    source = source,
                )
            }

            DiscoveredSource.SCAN -> {
                RawCandidate(
                    ip = host.ip,
                    name = host.name,
                    model = host.model,
                    source = source,
                )
            }

            DiscoveredSource.IB_SCAN -> {
                RawCandidate(
                    ip = host.ip,
                    source = source,
                    ibVersion =
                        host.ibVersion
                            ?.let { code ->
                                "${code / 100}.${(code % 100).toString().padStart(2, '0')}"
                            }.orEmpty(),
                )
            }
        }

    private fun classify(host: Host): DiscoveredSource? {
        if (host.idcAvailable) {
            return if (lan.mdnsResponds) DiscoveredSource.MDNS else DiscoveredSource.SCAN
        }
        if (host.ibAvailable) return DiscoveredSource.IB_SCAN
        return null
    }
}
