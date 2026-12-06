package app.tvlink.acceptance

import app.tvlink.link.DiscoveredSource
import app.tvlink.link.DiscoveryHandle
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.RawCandidate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Scripted discovery input over the fake LAN, implementing the same interface as the
 * real socket discovery. Reachability flags on each host play the role of probe
 * outcomes: IDC answering means an IDC sighting, IB-only means an IB-scan sighting.
 */
class LanDiscoveryInput(
    private val lan: Lan,
    dispatcher: CoroutineDispatcher,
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
                            onCandidate(
                                RawCandidate(
                                    ip = host.ip,
                                    name = host.name,
                                    model = host.model,
                                    source = source,
                                    ibVersion = host.ibVersion?.toString().orEmpty(),
                                ),
                            )
                        }
                    }
                }
                if (job.isActive) onFinished()
            }
        return DiscoveryHandle { job.cancel() }
    }

    private fun classify(host: Host): DiscoveredSource? {
        if (host.idcAvailable) {
            return if (lan.mdnsResponds) DiscoveredSource.MDNS else DiscoveredSource.SCAN
        }
        if (host.ibAvailable) return DiscoveredSource.IB_SCAN
        return null
    }
}
