# gts7l: USB tethering

USB tethering (Settings → Network → Hotspot & tethering → USB tethering, or
`svc usb setFunctions rndis`) did nothing on build `eng.caoanh.20261129.1348`: the host never
saw a network device, and after five seconds the framework went back to adb only. Fixed on
branch `claude/gts7l-usb-tether-41c728` (2026-11-29). Two causes, both in our vendor code.

## 1. The USB HAL lost the bind race with adbd

What the logs showed (tablet logcat, host `journalctl -k`):

```
UsbDeviceManager: Setting USB config to rndis
adbd    : UsbFfs: connection terminated: read 24 failed ... endpoint shutdown
usb-service.pc: functions 0x21: rndis_adb (0x4ee4)
usb-service.pc: bound rndis_adb to a600000.usb
adbd    : opening control endpoint /dev/usb-ffs/adb/ep0
adbd    : timed out while waiting for FUNCTIONFS_BIND, trying again     (every second)
Tethering: USB bcast connected:false configured:false rndis:true ncm:false
UsbDeviceManager: Setting USB config to                                  (5 s later: back to adb)
```

and on the host nothing at all between the disconnect and the adb-only device coming back.
`/config/usb_gadget/g1/UDC` was empty the whole time. Linking the same functions by hand
(`rndis.gs4 ffs.adb acm.gs8`, `ncm.gs9 ffs.adb acm.gs8`) enumerated at once on the host
(`rndis_host`, `cdc_ncm`), so the kernel, the configfs layout and the functions were fine.

The sequence:
1. The HAL unbinds the gadget. adbd gets `FUNCTIONFS_UNBIND`, ends its connection and closes
   its endpoints, a few tens of milliseconds later.
2. The HAL relinks the functions and binds 100 ms after the unbind. adbd's old endpoints
   still exist, so `ffs_ready("adb")` is true and the bind succeeds.
3. adbd then closes the old endpoint 0. FunctionFS unregisters the whole gadget when its
   daemon closes (`ffs_closed()` → `unregister_gadget_item()`): `UDC` is empty again.
4. adbd opens `ep0` again, writes its descriptors and waits 1 s for `FUNCTIONFS_BIND`.
   The HAL's monitor thread was meant to bind now, but it waited for inotify events on
   `/dev/usb-ffs/*`, and FunctionFS creates its endpoint files inside the kernel without
   fsnotify events. The monitor only woke every 30 s; adbd started over every second, and
   the framework gave up after 5 s.

Switching back to adb worked only because adbd was then mid-cycle with fresh descriptors.

Fix (`aosp-device/hals/usb/src/gadget.rs`): the monitor no longer uses inotify. While the
plan wants the gadget bound and it is not, it checks the FunctionFS endpoints every 100 ms
(well inside adbd's 1 s window); otherwise it sleeps on the UDC's `state` attribute
(`/sys/class/udc/a600000.usb/state`, `poll()` with `POLLPRI`, which the kernel notifies
when the gadget is unbound or disconnected), with a 2 s fallback. The FunctionFS watch rule
in `hal_pc_usb.te` went with it; the rule for creating and removing the on-demand function
directories (`configfs:dir { create rmdir }`, denied in the permissive log) came in.

## 2. The Ethernet service ran a DHCP client on the tethering interface

Once the gadget bound (by hand), tethering came up (`Tethering: Started tethering ...
TETHERING_USB`, dnsmasq, 10.x.y.z/24 on `usb0`, the host got an address and reached the
internet), but the Ethernet service also took `usb0`:

```
EthernetTracker: onInterfaceAdded: EthernetPort(usb0, ...) for reason: [REGEX]
EthernetNetworkFactory: Starting Ethernet IpClient(EthernetPort(usb0, ...))
dumpsys ethernet:  Ethernet interface name filter: (usb|eth)\d+
```

`config_ethernet_iface_regex` defaults to `*`, which since Android 15 means `(usb|eth)\d+`.
The gadget's RNDIS and NCM interfaces are `usb0`, so Ethernet ran an IpClient (DHCP client)
next to the tethering DHCP server on the same interface and offered it as an Ethernet
uplink (also the bring-up NCM link at boot).

Fix: `aosp-device/gts7l/rro-connectivity` (`gts7l_overlay_connectivity`, target
`com.android.connectivity.resources`) sets the regex to `eth\d+`. USB Ethernet adapters
still work: r8152/asix/cdc_ether ones are `eth%d`, and cdc_ncm ones are tracked by driver
name whatever their name.

## Checked

Build `eng.caoanh.20261129.1425` (main 32d7fcb plus this branch), flashed with
`tools/gts7l-android-flash.sh --yes --keep-data`, upstream Wi-Fi (the host's own access
point). The race still happens and the monitor now wins it:

```
15:07:30.052 UsbDeviceManager: Setting USB config to rndis
15:07:30.222 usb-service.pc: bound rndis_adb to a600000.usb      (set_functions)
15:07:30.287 usb-service.pc: bound rndis_adb to a600000.usb      (monitor, after adbd closed)
15:07:30.647 UsbDeviceManager: Usb state update CONFIGURED
15:07:30.705 Tethering: Started tethering ... TETHERING_USB
```

The host got 10.252.10.142/24 on `enp0s20f0u1` (rndis_host, 18d1:4ee4); ping 1.1.1.1 and
`curl https://www.google.com/generate_204` (204) through the tablet worked, the tablet's
dnsmasq answered DNS, `dumpsys tethering` showed `usb0 - TetheredState` with upstream
`wlan0`, and `dumpsys ethernet` tracked no interface. Back to adb only (18d1:4ee7) at once.
No `hal_pc_usb` denial in the log (SELinux is permissive on this build).

Commands:

```
adb shell svc usb setFunctions rndis       # or Settings → USB tethering
lsusb -d 18d1:                             # 18d1:4ee4 (RNDIS + adb)
ip -br addr show enp0s20f0u1               # host: 10.x.y.z/24 from the tablet's DHCP
ping -I enp0s20f0u1 1.1.1.1
curl --interface enp0s20f0u1 https://www.google.com/generate_204   # 204
dig @<tablet address> example.com          # the tablet's dnsmasq answers
adb shell dumpsys ethernet | grep filter   # eth\d+
adb shell svc usb setFunctions ""          # back to adb (18d1:4ee7)
```

adb stays up the whole time (the framework keeps ADB in every configuration while USB
debugging is on), and the ACM console stays in the configuration.
