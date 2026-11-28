package dev.nettools.core

enum class TunnelType(val label: String) {
    VXLAN("VXLAN (L2 over UDP)"),
    GRE("GRE (L3)"),
    GRETAP("GRETAP (L2 over GRE)"),
    IPIP("IPIP"),
}

/**
 * Kernel tunnel description. Generates iproute2 commands; executing them needs
 * root (CAP_NET_ADMIN) and kernel support (CONFIG_VXLAN / CONFIG_NET_IPGRE).
 *
 * Android uses policy routing (one table per Network + fwmark rules), so a
 * route in `main` is not seen by app sockets unless an `ip rule` points the
 * tunnel prefixes to it — [policyRule] takes care of that.
 */
data class TunnelSpec(
    val type: TunnelType,
    val name: String,
    val local: String,
    val remote: String = "",
    val underlayDev: String = "",
    val vni: Int = 100,
    val dstPort: Int = 4789,
    /** VXLAN multicast underlay group (flood & learn) instead of a unicast remote. */
    val group: String = "",
    val ttl: Int = 64,
    val greKey: String = "",
    val mtu: Int = 0,
    /** Overlay address, CIDR (e.g. 10.200.0.2/30). */
    val address: String = "",
    /** Prefixes routed through the tunnel (CIDR list). */
    val routes: List<String> = emptyList(),
    val policyRule: Boolean = true,
    val rulePref: Int = 5000,
) {
    fun validate(): List<String> = buildList {
        if (!Regex("^[a-zA-Z0-9_.-]{1,15}$").matches(name)) add("invalid interface name (max 15 chars)")
        if (local.isBlank() && type != TunnelType.VXLAN) add("local IP is required")
        if (type == TunnelType.VXLAN) {
            if (vni !in 0..0xFFFFFF) add("VNI out of 0..16777215")
            if (remote.isBlank() && group.isBlank()) add("set remote (unicast) or group (multicast)")
            if (group.isNotBlank() && underlayDev.isBlank()) add("multicast VXLAN requires the underlay 'dev'")
        } else if (remote.isBlank()) add("remote IP is required")
    }

    fun upCommands(): List<String> = buildList {
        val ttlPart = " ttl $ttl"
        when (type) {
            TunnelType.VXLAN -> {
                val sb = StringBuilder("ip link add $name type vxlan id $vni dstport $dstPort")
                if (group.isNotBlank()) sb.append(" group $group") else sb.append(" remote $remote")
                if (local.isNotBlank()) sb.append(" local $local")
                if (underlayDev.isNotBlank()) sb.append(" dev $underlayDev")
                sb.append(ttlPart)
                add(sb.toString())
            }
            TunnelType.GRE, TunnelType.GRETAP -> {
                val kind = if (type == TunnelType.GRE) "gre" else "gretap"
                val sb = StringBuilder("ip link add $name type $kind remote $remote local $local$ttlPart")
                if (greKey.isNotBlank()) sb.append(" key $greKey")
                if (underlayDev.isNotBlank()) sb.append(" dev $underlayDev")
                add(sb.toString())
            }
            TunnelType.IPIP -> add("ip link add $name type ipip remote $remote local $local$ttlPart" +
                (if (underlayDev.isNotBlank()) " dev $underlayDev" else ""))
        }
        if (mtu > 0) add("ip link set $name mtu $mtu")
        if (address.isNotBlank()) add("ip addr add $address dev $name")
        add("ip link set $name up")
        // multicast over the overlay needs the MULTICAST flag (GRE has NOARP|no multicast by default)
        add("ip link set $name multicast on")
        for (r in routes) {
            add("ip route replace $r dev $name")
            if (policyRule) add("ip rule add to $r lookup main pref $rulePref")
        }
        if (policyRule && address.isNotBlank()) {
            add("ip rule add from ${address.substringBefore('/')} lookup main pref $rulePref")
        }
    }

    fun downCommands(): List<String> = buildList {
        if (policyRule) {
            for (r in routes) add("ip rule del to $r lookup main pref $rulePref")
            if (address.isNotBlank()) add("ip rule del from ${address.substringBefore('/')} lookup main pref $rulePref")
        }
        add("ip link del $name")
    }

    /** Overhead the tunnel adds to each packet (outer IPv4 included). */
    fun overheadBytes(): Int = when (type) {
        TunnelType.VXLAN -> 50
        TunnelType.GRE -> 24 + (if (greKey.isNotBlank()) 4 else 0)
        TunnelType.GRETAP -> 38 + (if (greKey.isNotBlank()) 4 else 0)
        TunnelType.IPIP -> 20
    }
}
