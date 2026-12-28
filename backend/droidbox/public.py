"""Public addressing shared by the stdlib launcher and the Core runtime."""
import ipaddress
import re
from urllib.parse import urlsplit

# Fetch standard bad ports. Browsers refuse these before sending a request.
BLOCKED = {
    1, 7, 9, 11, 13, 15, 17, 19, 20, 21, 22, 23, 25, 37, 42, 43, 53, 69,
    77, 79, 87, 95, 101, 102, 103, 104, 109, 110, 111, 113, 115, 117, 119,
    123, 135, 137, 139, 143, 161, 179, 389, 427, 465, 512, 513, 514, 515,
    526, 530, 531, 532, 540, 548, 554, 556, 563, 587, 601, 636, 989, 990,
    993, 995, 1719, 1720, 1723, 2049, 3659, 4045, 5060, 5061, 6000, 6566,
    *range(6665, 6670), 6697, 10080,
}
PRIVATE = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))


def port(values):
    fallback = values.get("DROIDBOX_LISTEN_PORT") or "8000" if values.get("DROIDBOX_AGENT_ORIGIN") else "8080"
    value = (values.get("DROIDBOX_PORT") or values.get("MCP_PORT") or values.get("WEB_PORT")
             or fallback)
    if not re.fullmatch("[1-9][0-9]{0,4}", value) or int(value) > 65535 or int(value) in BLOCKED:
        raise ValueError("Invalid or browser-blocked port. Set DROIDBOX_PORT=8080 or another allowed port.")
    return value


def listen_port(values):
    # Compose maps the selected public port onto a fixed internal socket.
    if values.get("DROIDBOX_COMPOSE") == "1":
        return 8000
    if values.get("DROIDBOX_AGENT_ORIGIN"):
        return int(port(values))
    return int(values.get("DROIDBOX_LISTEN_PORT", "8000"))


def local_ip(value):
    try:
        address = ipaddress.IPv4Address(value)
        return address.is_loopback or any(address in net for net in PRIVATE)
    except ValueError:
        return False


def https_origin(value):
    u = urlsplit(value)
    if (not u.hostname or u.scheme != "https" or u.username is not None or u.path or u.query
            or u.fragment or u.port == 0 or value != "https://" + u.netloc or not value.isascii()
            or not re.fullmatch(r"[\w.\-:\[\]]+", u.netloc) or u.hostname == "0.0.0.0"):
        raise ValueError("Expected a bare HTTPS origin, without path or credentials")
    if u.port in BLOCKED:
        raise ValueError("Browser-blocked public HTTPS port")
    host = f"[{u.hostname}]" if ":" in u.hostname else u.hostname
    return "https://" + host + (f":{u.port}" if u.port and u.port != 443 else "")


def origin(values):
    """None means the original loopback ADB-only deployment."""
    legacy = values.get("DROIDBOX_AGENT_ORIGIN")
    external = values.get("DROIDBOX_PUBLIC_URL")
    if legacy and external:
        raise ValueError("Choose DROIDBOX_PUBLIC_URL or legacy DROIDBOX_AGENT_ORIGIN, not both")
    if not legacy and (values.get("DROIDBOX_TLS_CERT") or values.get("DROIDBOX_TLS_KEY")):
        raise ValueError("Legacy TLS files require DROIDBOX_AGENT_ORIGIN. Unset them for HTTP/proxy mode.")
    bind = values.get("DROIDBOX_AGENT_BIND") or "127.0.0.1"
    if not local_ip(bind):
        raise ValueError("Bind one private LAN IPv4 or loopback address")
    if legacy or external:
        result = https_origin(legacy or external)
        if legacy:
            advertised = urlsplit(result).port or 443
            published = port(values)
            if advertised != int(published):
                raise ValueError(
                    f"DROIDBOX_AGENT_ORIGIN port {advertised} differs from published port {published}. "
                    f"Set DROIDBOX_PORT={advertised} or correct DROIDBOX_AGENT_ORIGIN. "
                    "For external HTTPS termination use DROIDBOX_PUBLIC_URL only.")
            if values.get("DROIDBOX_LISTEN_PORT") and values["DROIDBOX_LISTEN_PORT"] != published:
                raise ValueError("Native DROIDBOX_LISTEN_PORT must match DROIDBOX_PORT for pinned TLS")
    elif values.get("DROIDBOX_AGENT_MODE") == "1":
        p = port(values)
        result = f"http://{bind}" + ("" if p == "80" else ":" + p)
    else:
        return None
    if values.get("WEB_ORIGIN") and values["WEB_ORIGIN"] != result:
        raise ValueError("Remove stale WEB_ORIGIN or match the configured public origin")
    return result
