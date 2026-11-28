# Net Tools — multicast hammer & troubleshooting de rede para Android

App Android (Kotlin + Jetpack Compose, minSdk 26) para testar multicast e
diagnosticar rede direto do celular, pensado para ambientes de baixa latência
(market data, trading):

| Aba | O que faz | Root? |
|-----|-----------|-------|
| **Hammer TX** | Gera tráfego UDP multicast/unicast com taxa precisa (pps, burst), tamanho, TTL, DSCP, stream ID. Modo **VXLAN em userspace**: encapsula o tráfego e manda direto para um VTEP remoto. | não |
| **Hammer RX** | Faz join (*,G) ou **SSM (S,G)** em vários grupos; mede perda, duplicados, reordenação, jitter (RFC 3550), OWD, **max gap** (stalls/microbursts), pps/Mbps. Conta também tráfego que não é do hammer (ex.: um feed real). Modo **VXLAN decap** em userspace. | não |
| **Ping** | ICMP echo via *ping socket* do kernel (sem root), TTL/DSCP/tamanho/intervalo, min/avg/max/mdev/p99. | não |
| **Trace** | Traceroute ICMP com probes de TTL em paralelo (lotes de 8). | não |
| **Routes** | Redes do Android (LinkProperties: endereços, rotas, DNS), interfaces, `ip rule`, `ip route table all`, `ip maddr` + shell livre. | opcional |
| **Tunnel** | Cria/remove túneis de kernel **VXLAN** (unicast ou multicast underlay), **GRE**, **GRETAP**, **IPIP** com endereço, MTU, rotas e `ip rule`. Mostra os comandos antes de executar. | **sim** |

## Build

```bash
./gradlew testDebugUnitTest   # testes unitários + integração real via loopback
./gradlew assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

O CI (`.github/workflows/android.yml`) roda os testes e publica o APK como artefato.

## Formato do pacote (MCHM)

32 bytes de header, big-endian, seguido de padding até o tamanho configurado:

```
magic "MCHM" u32 | ver u8 | flags u8 | hdrlen u16 | stream u32 | seq u64 | tx_epoch_ns u64 | rsvd u32
```

`tools/mchammer.py` fala o mesmo formato, então um servidor Linux pode ser a outra ponta:

```bash
python3 tools/mchammer.py send 239.1.1.1 5000 --pps 10000 --size 256 --ttl 8 --iface-ip 192.168.1.10
python3 tools/mchammer.py recv 239.1.1.1 5000 --source 192.168.1.50   # SSM
```

## Decisões de engenharia (latência / Android)

- **Thread dedicada, zero alocação no hot path**: `DirectByteBuffer` pré-montado; a cada pacote só `seq` e timestamp são reescritos. Socket UDP *conectado* (evita lookup de rota por envio).
- **Pacer híbrido**: `parkNanos` até ~200 µs antes do deadline e busy-spin no final; deadlines absolutos (`start + n·period`), sem drift acumulado.
- **RX**: um canal por grupo, *bind no endereço do grupo* (o kernel filtra por destino, então grupos na mesma porta ficam separados), tudo num `Selector`; drena o socket inteiro por wakeup. **Busy-poll** opcional (`selectNow`) para menor latência às custas de 1 core. `SO_RCVBUF` de 8 MB.
- **Relógio**: epoch ancorado uma vez + `nanoTime` → resolução de ns e monotônico. OWD só é válido com relógios sincronizados (PTP/NTP); jitter e gaps não dependem disso.
- **Wi-Fi**: `MulticastLock` (sem ele o driver descarta multicast), `WIFI_MODE_FULL_LOW_LATENCY` (desliga power-save: DTIM/PS-Poll adiciona dezenas a centenas de ms de jitter) e wake lock parcial durante o teste.
- **Multi-network**: com interface escolhida, o socket é preso ao `Network` correspondente (`Network.bindSocket`). Sem isso, se o Wi-Fi não tem internet o Android manda unicast pelo 4G.
- **VXLAN userspace** (RFC 7348): VXLAN | Ethernet (MAC 01:00:5e mapeado do grupo) | IPv4 (checksum calculado) | UDP. Permite injetar multicast numa fábrica EVPN/VXLAN ou num VTEP Linux sem root. GRE precisa de raw socket (proto 47), por isso só via kernel/root.
- **Túneis de kernel no Android**: o Android usa policy routing (uma tabela por Network + regras por fwmark). Uma rota na `main` não é vista pelos sockets dos apps sem `ip rule`; a opção *"Add ip rule → main"* cria `ip rule add to <prefixo> lookup main pref 5000` (e remove no teardown). GRE vem sem flag MULTICAST, o app liga com `ip link set <tun> multicast on`.

## Exemplo: VXLAN entre o celular e um Linux

No Linux (VTEP 192.168.1.50):

```bash
ip link add vx100 type vxlan id 100 dstport 4789 remote <ip-do-celular> local 192.168.1.50 dev eth0
ip addr add 10.200.0.1/24 dev vx100 && ip link set vx100 up
python3 tools/mchammer.py recv 239.1.1.1 5000 --iface-ip 10.200.0.1
```

No app, **Hammer TX** → *Encapsulate in VXLAN*: VTEP `192.168.1.50`, VNI `100`, inner src `10.200.0.2`, grupo `239.1.1.1:5000`.
Sem root nenhum: o encapsulamento é feito pelo app.

## Limitações conhecidas

- Taxa máxima depende do SoC/driver Wi-Fi (tipicamente dezenas a poucas centenas de kpps); erros `ENOBUFS` são contados como `errors` no TX.
- Traceroute usa o binário `ping` do sistema; o tempo dos hops intermediários é aproximado (nível de processo). O hop de destino mostra o RTT real.
- `ip route`/`ip rule` sem root podem ser bloqueados pelo SELinux (Android 11+); a aba Routes mostra as rotas via API do Android de qualquer forma.
- O teste para quando o app sai do primeiro plano por muito tempo (não há foreground service ainda).

## Roadmap

- Foreground service para testes longos com a tela apagada
- Exportar resultados (CSV/JSON) e histograma de latência
- IGMP/MLD: mostrar membership (`/proc/net/igmp`) e gerar joins/leaves em massa
- Teste TCP (connect latency / throughput) e DNS

Licença: Apache 2.0 (ver `LICENSE`).
