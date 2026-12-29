-- AAscreen (WirePlumber 0.4): act as a phone (hands-free audio gateway) without a desktop session.
bluez_monitor.properties["with-logind"] = false
bluez_monitor.properties["bluez5.roles"] = "[ hfp_ag hsp_ag a2dp_source ]"
bluez_monitor.properties["bluez5.hfphsp-backend"] = "native"
