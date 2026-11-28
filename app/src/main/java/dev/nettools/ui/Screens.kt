package dev.nettools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.nettools.core.TunnelType
import dev.nettools.core.Vxlan

@Composable
private fun Screen(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) { content() }
}

@Composable
private fun StartStop(running: Boolean, onStart: () -> Unit, onStop: () -> Unit, startLabel: String = "Start", extra: @Composable () -> Unit = {}) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onStart, enabled = !running) { Text(startLabel) }
        OutlinedButton(onClick = onStop, enabled = running) { Text("Stop") }
        extra()
    }
}

@Composable
private fun IfaceHint(vm: MainViewModel) {
    val names = remember { vm.ifaceNames() }
    Text("interfaces: ${names.joinToString()}", style = MaterialTheme.typography.bodySmall)
}

// ============================ HAMMER ============================

@Composable
fun HammerScreen(vm: MainViewModel) {
    var mode by rememberSaveable { mutableIntStateOf(1) }
    Screen {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf("Send (TX)", "Receive (RX)").forEachIndexed { i, l ->
                SegmentedButton(selected = mode == i, onClick = { mode = i }, shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(l) }
            }
        }
        if (mode == 0) HammerTx(vm) else HammerRx(vm)
    }
}

@Composable
private fun HammerTx(vm: MainViewModel) {
    val ro = !vm.txRunning
    Section("Destination") {
        FieldRow {
            Field("Group / host", vm.txTarget, { vm.txTarget = it }, Modifier.weight(2f), enabled = ro)
            Field("Port", vm.txPort, { vm.txPort = it }, Modifier.weight(1f), numeric = true, enabled = ro)
        }
        FieldRow {
            Field("Interface (auto)", vm.txIface, { vm.txIface = it }, Modifier.weight(1f), enabled = ro)
            Field("TTL", vm.txTtl, { vm.txTtl = it }, Modifier.weight(0.6f), numeric = true, enabled = ro)
            Field("DSCP", vm.txDscp, { vm.txDscp = it }, Modifier.weight(0.6f), numeric = true, enabled = ro)
        }
        IfaceHint(vm)
        Toggle("Multicast loopback", vm.txLoop, { vm.txLoop = it }, ro)
    }
    Section("Load") {
        FieldRow {
            Field("pps (0=max)", vm.txPps, { vm.txPps = it }, Modifier.weight(1f), numeric = true, enabled = ro)
            Field("Burst", vm.txBurst, { vm.txBurst = it }, Modifier.weight(0.7f), numeric = true, enabled = ro)
            Field("Bytes", vm.txSize, { vm.txSize = it }, Modifier.weight(0.7f), numeric = true, enabled = ro)
        }
        FieldRow {
            Field("Count (0=∞)", vm.txCount, { vm.txCount = it }, Modifier.weight(1f), numeric = true, enabled = ro)
            Field("Stream ID", vm.txStream, { vm.txStream = it }, Modifier.weight(1f), numeric = true, enabled = ro)
        }
    }
    Section("VXLAN encapsulation (userspace, no root)") {
        Toggle("Encapsulate in VXLAN towards a VTEP", vm.txVxlan, { vm.txVxlan = it }, ro)
        if (vm.txVxlan) {
            FieldRow {
                Field("Remote VTEP", vm.txVtep, { vm.txVtep = it }, Modifier.weight(2f), enabled = ro)
                Field("UDP", vm.txVtepPort, { vm.txVtepPort = it }, Modifier.weight(1f), numeric = true, enabled = ro)
            }
            FieldRow {
                Field("VNI", vm.txVni, { vm.txVni = it }, Modifier.weight(1f), numeric = true, enabled = ro)
                Field("Inner src IP", vm.txInnerSrc, { vm.txInnerSrc = it }, Modifier.weight(2f), enabled = ro)
            }
            Text("Inner frame: dst MAC 01:00:5e:… derived from the group, +${Vxlan.OVERHEAD}B overhead.", style = MaterialTheme.typography.bodySmall)
        }
    }
    StartStop(vm.txRunning, vm::startTx, vm::stopTx, "Start hammer")
    if (vm.txStatus.isNotEmpty()) Mono(vm.txStatus, Modifier.padding(top = 8.dp))
    LogView(vm.txLog)
}

@Composable
private fun HammerRx(vm: MainViewModel) {
    val ro = !vm.rxRunning
    Section("Subscription") {
        Field("Groups (comma separated)", vm.rxGroups, { vm.rxGroups = it }, Modifier.fillMaxWidth(), enabled = ro)
        FieldRow {
            Field("Port", vm.rxPort, { vm.rxPort = it }, Modifier.weight(1f), numeric = true, enabled = ro)
            Field("SSM source (opt.)", vm.rxSource, { vm.rxSource = it }, Modifier.weight(2f), enabled = ro)
        }
        Field("Interface (auto)", vm.rxIface, { vm.rxIface = it }, Modifier.fillMaxWidth(), enabled = ro)
        IfaceHint(vm)
        Toggle("Busy-poll (lowest latency, 100% of one core)", vm.rxBusy, { vm.rxBusy = it }, ro)
    }
    Section("VXLAN decapsulation (userspace, no root)") {
        Toggle("Listen for VXLAN and decapsulate", vm.rxVxlan, { vm.rxVxlan = it }, ro)
        if (vm.rxVxlan) {
            FieldRow {
                Field("UDP", vm.rxVxlanPort, { vm.rxVxlanPort = it }, Modifier.weight(1f), numeric = true, enabled = ro)
                Field("VNI filter", vm.rxVni, { vm.rxVni = it }, Modifier.weight(1f), numeric = true, enabled = ro)
            }
            Field("Underlay group (BUM, opt.)", vm.rxUnderlay, { vm.rxUnderlay = it }, Modifier.fillMaxWidth(), enabled = ro)
            Text("Groups above filter the inner destination (empty = all). Port 0 = any inner port.", style = MaterialTheme.typography.bodySmall)
        }
    }
    StartStop(vm.rxRunning, vm::startRx, vm::stopRx, "Join") {
        OutlinedButton(onClick = vm::resetRx) { Text("Reset") }
    }
    for (r in vm.rxRows) {
        val s = r.snap
        Section(s.key) {
            Mono(buildString {
                appendLine("rx %,d   %,.0f pps   %.2f Mbps".format(s.received, r.pps, r.mbps))
                appendLine("lost %,d (%.4f%%)  dup %,d  reord %,d".format(s.lost, s.lossPct, s.duplicates, s.reordered))
                appendLine("jitter ${fmtUs(s.jitterNs)}   max gap ${fmtUs(s.maxGapNs)}")
                appendLine("owd last ${fmtUs(s.lastLatencyNs)} min ${fmtUs(s.minLatencyNs)}")
                append("    avg ${fmtUs(s.avgLatencyNs)} max ${fmtUs(s.maxLatencyNs)}   seq ${s.maxSeq}")
            })
        }
    }
    if (vm.rxRaw.isNotEmpty()) Section("Non-hammer traffic (e.g. real feeds)") {
        Mono(vm.rxRaw.joinToString("\n") { "%s\n  %,d pkts  %,.0f pps  %.2f Mbps  max gap %.1f µs".format(it.key, it.packets, it.pps, it.mbps, it.maxGapUs) })
    }
    if (vm.rxRows.isNotEmpty()) Text("OWD (one-way delay) is only meaningful with PTP/NTP-synced clocks; jitter and gaps are not affected.", style = MaterialTheme.typography.bodySmall)
    LogView(vm.rxLog)
}

// ============================ PING / TRACE ============================

@Composable
fun PingScreen(vm: MainViewModel) = Screen {
    Section("ICMP echo (unprivileged ping socket)") {
        Field("Host", vm.pingHost, { vm.pingHost = it }, Modifier.fillMaxWidth())
        FieldRow {
            Field("Count (0=∞)", vm.pingCount, { vm.pingCount = it }, Modifier.weight(1f), numeric = true)
            Field("Interval ms", vm.pingInterval, { vm.pingInterval = it }, Modifier.weight(1f), numeric = true)
        }
        FieldRow {
            Field("Payload", vm.pingSize, { vm.pingSize = it }, Modifier.weight(1f), numeric = true)
            Field("TTL", vm.pingTtl, { vm.pingTtl = it }, Modifier.weight(1f), numeric = true)
            Field("DSCP", vm.pingDscp, { vm.pingDscp = it }, Modifier.weight(1f), numeric = true)
        }
    }
    StartStop(vm.pingRunning, vm::startPing, vm::stopPing, "Ping") { OutlinedButton(onClick = vm.pingLog::clear) { Text("Clear") } }
    LogView(vm.pingLog)
}

@Composable
fun TraceScreen(vm: MainViewModel) = Screen {
    Section("Traceroute (ICMP, parallel TTL probes)") {
        Field("Host", vm.traceHost, { vm.traceHost = it }, Modifier.fillMaxWidth())
        FieldRow {
            Field("Max hops", vm.traceMaxHops, { vm.traceMaxHops = it }, Modifier.weight(1f), numeric = true)
            Field("Timeout s", vm.traceTimeout, { vm.traceTimeout = it }, Modifier.weight(1f), numeric = true)
        }
    }
    StartStop(vm.traceRunning, vm::startTrace, vm::stopTrace, "Trace") { OutlinedButton(onClick = vm.traceLog::clear) { Text("Clear") } }
    LogView(vm.traceLog)
}

// ============================ ROUTES / SHELL ============================

@Composable
fun RoutesScreen(vm: MainViewModel) = Screen {
    Toggle("Use root (su) for ip commands", vm.useRoot, { vm.useRoot = it })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = vm::refreshRoutes) { Text("Refresh routes") }
    }
    if (vm.routesText.isNotEmpty()) Mono(vm.routesText, Modifier.padding(top = 8.dp))
    Section("Shell") {
        OutlinedTextField(vm.shellCmd, { vm.shellCmd = it }, Modifier.fillMaxWidth(), label = { Text("command") },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = vm::runShell) { Text("Run") }
            OutlinedButton(onClick = vm.shellLog::clear) { Text("Clear") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
            for (c in listOf("ip -s link", "ip neigh", "ss -uanp", "cat /proc/net/igmp")) {
                FilterChip(selected = false, onClick = { vm.shellCmd = c }, label = { Text(c, style = MaterialTheme.typography.labelSmall) })
            }
        }
    }
    LogView(vm.shellLog)
}

// ============================ TUNNELS ============================

@Composable
fun TunnelScreen(vm: MainViewModel) = Screen {
    Section("Kernel tunnel (root)") {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TunnelType.entries.forEach { t ->
                FilterChip(selected = vm.tunType == t, onClick = {
                    vm.tunType = t
                    vm.tunName = when (t) { TunnelType.VXLAN -> "vx${vm.tunVni}"; TunnelType.GRE -> "gre1"; TunnelType.GRETAP -> "gretap1"; TunnelType.IPIP -> "ipip1" }
                    vm.tunMtu = (1500 - vm.tunnelSpec().copy(type = t).overheadBytes()).toString()
                }, label = { Text(t.name) })
            }
        }
        Text(vm.tunType.label, style = MaterialTheme.typography.bodySmall)
        FieldRow {
            Field("Name", vm.tunName, { vm.tunName = it }, Modifier.weight(1f))
            Field("Underlay dev", vm.tunDev, { vm.tunDev = it }, Modifier.weight(1f))
        }
        FieldRow {
            Field("Local IP", vm.tunLocal, { vm.tunLocal = it }, Modifier.weight(1f))
            OutlinedButton(onClick = vm::fillLocalFromDev, Modifier.padding(top = 8.dp)) { Text("from dev") }
        }
        Field(if (vm.tunType == TunnelType.VXLAN) "Remote VTEP (unicast)" else "Remote IP", vm.tunRemote, { vm.tunRemote = it }, Modifier.fillMaxWidth())
        if (vm.tunType == TunnelType.VXLAN) {
            FieldRow {
                Field("VNI", vm.tunVni, { vm.tunVni = it }, Modifier.weight(1f), numeric = true)
                Field("dstport", vm.tunDstPort, { vm.tunDstPort = it }, Modifier.weight(1f), numeric = true)
            }
            Field("Underlay mcast group (instead of remote)", vm.tunGroup, { vm.tunGroup = it }, Modifier.fillMaxWidth())
        }
        if (vm.tunType == TunnelType.GRE || vm.tunType == TunnelType.GRETAP) {
            Field("GRE key (opt.)", vm.tunKey, { vm.tunKey = it }, Modifier.fillMaxWidth())
        }
        FieldRow {
            Field("TTL", vm.tunTtl, { vm.tunTtl = it }, Modifier.weight(1f), numeric = true)
            Field("MTU", vm.tunMtu, { vm.tunMtu = it }, Modifier.weight(1f), numeric = true)
        }
        Field("Overlay address (CIDR)", vm.tunAddr, { vm.tunAddr = it }, Modifier.fillMaxWidth())
        Field("Routes via tunnel (CIDR, comma)", vm.tunRoutes, { vm.tunRoutes = it }, Modifier.fillMaxWidth())
        Toggle("Add ip rule → main (Android policy routing)", vm.tunRule, { vm.tunRule = it })
    }
    Section("Commands") {
        val spec = vm.tunnelSpec()
        Mono((spec.upCommands().map { "+ $it" } + spec.downCommands().map { "- $it" }).joinToString("\n"))
        spec.validate().forEach { Text("✗ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = vm::tunnelUp) { Text("Bring up") }
        OutlinedButton(onClick = vm::tunnelDown) { Text("Tear down") }
        OutlinedButton(onClick = vm.tunLog::clear) { Text("Clear") }
    }
    LogView(vm.tunLog)
}
