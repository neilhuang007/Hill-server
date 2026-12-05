#!/usr/bin/env python3
"""Validate the deployment environment without executing or printing credentials."""

import argparse
import ipaddress
import os
from pathlib import Path
import re
import stat
import sys
from urllib.parse import urlsplit
from uuid import UUID


ASSIGNMENT = re.compile(r"([A-Z][A-Z0-9_]*)=(?:'([^'\\\r\n]*)'|\"([^\"\\\r\n]*)\"|([^\s'\"\\]+))")
DNS_HOST = re.compile(r"(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z][a-zA-Z0-9-]{0,62}")
SUPPORTED = {
    "HILL175_GALLERY_PUBLIC_URL",  # Previous name of the public campus website origin.
    "HILL175_AUTH_MODE", "HILL175_ENTRA_TENANT_ID", "HILL175_ENTRA_CLIENT_ID",
    "HILL175_ENTRA_CLIENT_SECRET", "HILL175_ENTRA_REQUIRED_ROLE",
    "HILL175_ENTRA_STAFF_ROLE", "HILL175_ENTRA_MODERATOR_ROLE", "HILL175_ENTRA_ADMINISTRATOR_ROLE",
    "HILL175_AUTH_PUBLIC_URL", "HILL175_AUTH_PORT", "HILL175_MAX_LINKED_ACCOUNTS",
    "HILL175_ORIGIN_CERT", "HILL175_ORIGIN_KEY", "HILL175_AOP_CA",
    "HILL175_BEDROCK_ENABLED", "HILL175_BEDROCK_PORT",
    "HILL175_CAMPUS_SITE_PUBLIC_URL", "HILL175_BEDROCK_PUBLIC_URL", "HILL175_CAMPUS_PACK_PUBLIC_URL",
    "HILL175_NGINX_PROXY_PROTOCOL_PORT", "HILL175_TRUSTED_PROXY_RANGES", "HILL175_REQUIRE_PROXY_CLIENT_CERT",
    "HILL175_ADMIN_UNLOCK_SHA256", "HILL175_PACKET_REPLAY_ENABLED",
    "HILL175_STUDENT_DOWNLOAD_URL", "HILL175_STUDENT_DOWNLOAD_PORT",
}


def read_environment(path: Path, check_permissions: bool = True) -> dict[str, str]:
    if path.is_symlink() or not path.is_file():
        raise ValueError("Environment file must be an existing regular file, not a symlink")
    metadata = path.stat()
    if check_permissions and os.name == "posix":
        if metadata.st_uid != 0 or stat.S_IMODE(metadata.st_mode) & 0o077:
            raise ValueError("Environment file must be owned by root with mode 0600")
    values = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        match = ASSIGNMENT.fullmatch(line)
        if not match:
            raise ValueError(f"Unsupported environment syntax on line {number}; use KEY='value'")
        key = match[1]
        if key not in SUPPORTED or key in values:
            raise ValueError(f"Unknown or repeated environment key on line {number}")
        values[key] = next(value for value in match.groups()[1:] if value is not None)
    legacy_site = values.pop("HILL175_GALLERY_PUBLIC_URL", None)
    if legacy_site:
        values.setdefault("HILL175_CAMPUS_SITE_PUBLIC_URL", legacy_site)
    return values


def custom_proxy_ranges(values):
    entries = [entry.strip() for entry in values.get("HILL175_TRUSTED_PROXY_RANGES", "cloudflare").split(",")]
    if any(not entry for entry in entries):
        raise ValueError("HILL175_TRUSTED_PROXY_RANGES contains an empty entry")
    networks = [ipaddress.ip_network(entry, strict=True) for entry in entries if entry.lower() != "cloudflare"]
    return networks, len(networks) != len(entries)


def download_url(values):
    if "HILL175_STUDENT_DOWNLOAD_URL" in values:
        return values["HILL175_STUDENT_DOWNLOAD_URL"]
    origin = values.get("HILL175_AUTH_PUBLIC_URL")
    return origin.rstrip("/") + "/student-map/" if origin and values.get("HILL175_AUTH_MODE") == "microsoft" else ""


def validate(values: dict[str, str], expected_mode: str | None = None) -> tuple[str, int]:
    mode = values.get("HILL175_AUTH_MODE", "")
    if mode not in {"development", "microsoft"}:
        raise ValueError("HILL175_AUTH_MODE must explicitly be development or microsoft")
    if expected_mode and mode != expected_mode:
        raise ValueError("Installer mode differs from the environment file; no settings were changed")
    if "HILL175_ADMIN_UNLOCK_SHA256" in values and not re.fullmatch(r"[a-fA-F0-9]{64}", values["HILL175_ADMIN_UNLOCK_SHA256"]):
        raise ValueError("Invalid administrator bootstrap digest")
    if values.get("HILL175_PACKET_REPLAY_ENABLED", "false") not in {"true", "false"}:
        raise ValueError("HILL175_PACKET_REPLAY_ENABLED must be true or false")
    if values.get("HILL175_BEDROCK_ENABLED", "true") not in {"true", "false"}:
        raise ValueError("HILL175_BEDROCK_ENABLED must be true or false")
    if not 1024 <= int(values.get("HILL175_BEDROCK_PORT", "19132")) <= 65534:
        raise ValueError("HILL175_BEDROCK_PORT must be between 1024 and 65534")
    if "HILL175_NGINX_PROXY_PROTOCOL_PORT" in values:
        if not 1024 <= int(values["HILL175_NGINX_PROXY_PROTOCOL_PORT"]) <= 65535:
            raise ValueError("HILL175_NGINX_PROXY_PROTOCOL_PORT must be between 1024 and 65535")
    project_hosts = set()
    for key in ("HILL175_CAMPUS_SITE_PUBLIC_URL", "HILL175_BEDROCK_PUBLIC_URL", "HILL175_CAMPUS_PACK_PUBLIC_URL"):
        if key not in values:
            continue
        url = urlsplit(values[key])
        if key == "HILL175_CAMPUS_PACK_PUBLIC_URL" and url.scheme == "http":
            if (url.username is not None or url.password is not None or url.query or url.fragment
                    or url.path not in ("", "/") or url.port == 0):
                raise ValueError("Use a bare HTTP origin for the LAN campus pack")
            if url.hostname in {"localhost", "127.0.0.1", "::1"}:
                continue
            address = ipaddress.IPv4Address(url.hostname or "")
            if not any(address in ipaddress.ip_network(cidr) for cidr in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
                raise ValueError("An HTTP campus pack must use the game's private LAN address")
            continue
        if (url.scheme != "https" or not url.hostname or url.username or url.password
                or url.port not in (None, 443) or url.path not in ("", "/") or url.query or url.fragment
                or not DNS_HOST.fullmatch(url.hostname)):
            raise ValueError(f"{key} must be an HTTPS origin on port 443 with a DNS hostname")
        if key == "HILL175_CAMPUS_PACK_PUBLIC_URL":
            continue
        if url.hostname in project_hosts:
            raise ValueError("Use different hostnames for the campus tour and Bedrock signaling")
        project_hosts.add(url.hostname)
    download_keys = {key for key in values if key.startswith("HILL175_STUDENT_DOWNLOAD_")}
    if download_keys or download_url(values):
        if "HILL175_STUDENT_DOWNLOAD_EXPORT" in values:
            raise ValueError("Remove the obsolete shared student export setting for personal downloads")
        download = urlsplit(download_url(values))
        if (download.scheme != "https" or not DNS_HOST.fullmatch(download.hostname or "")
                or download.port not in (None, 443) or download.username is not None or download.password is not None
                or download.path != "/student-map/" or download.query or download.fragment):
            raise ValueError("Personal campus downloads require an HTTPS hostname on port 443 with path /student-map/")
        if download.hostname == urlsplit(values.get("HILL175_BEDROCK_PUBLIC_URL", "")).hostname:
            raise ValueError("Use different hostnames for personal downloads and Bedrock signaling")
        download_port = int(values.get("HILL175_STUDENT_DOWNLOAD_PORT", "8791"))
        reserved_ports = {8788, int(values.get("HILL175_AUTH_PORT", "8087")),
                          int(values.get("HILL175_BEDROCK_PORT", "19132"))}
        if not 1024 <= download_port <= 65535 or download_port in reserved_ports:
            raise ValueError("Student download port must be an unused unprivileged loopback port")
    if mode == "development":
        return mode, 8087
    for key in ("HILL175_ENTRA_TENANT_ID", "HILL175_ENTRA_CLIENT_ID"):
        value = values.get(key, "")
        try:
            parsed = UUID(value)
        except ValueError:
            raise ValueError(f"{key} must be a GUID") from None
        if str(parsed) != value.lower() or parsed.int == 0:
            raise ValueError(f"{key} must be a nonzero canonical GUID")
    secret = values.get("HILL175_ENTRA_CLIENT_SECRET", "")
    if not secret.strip() or secret.startswith("replace-with-"):
        raise ValueError("HILL175_ENTRA_CLIENT_SECRET must contain the client secret value")
    roles = [values.get(key, default) for key, default in (
        ("HILL175_ENTRA_REQUIRED_ROLE", "Hill175.Student"),
        ("HILL175_ENTRA_STAFF_ROLE", "Hill175.Staff"),
        ("HILL175_ENTRA_MODERATOR_ROLE", "Hill175.Moderator"),
        ("HILL175_ENTRA_ADMINISTRATOR_ROLE", "Hill175.Administrator"),
    )]
    if any(not re.fullmatch(r"[A-Za-z0-9._-]{1,100}", role) for role in roles) or len(set(roles)) != 4:
        raise ValueError("Microsoft app role values must be valid and distinct")
    url = urlsplit(values.get("HILL175_AUTH_PUBLIC_URL", ""))
    if (url.scheme != "https" or not url.hostname or url.username or url.password
            or url.path not in {"", "/"} or url.query or url.fragment):
        raise ValueError("HILL175_AUTH_PUBLIC_URL must be an HTTPS origin without a path")
    if url.hostname in project_hosts:
        raise ValueError("Use a different hostname for authentication and each project site")
    try:
        port = int(values.get("HILL175_AUTH_PORT", "8087"))
        cap = int(values.get("HILL175_MAX_LINKED_ACCOUNTS", "4"))
        if url.port not in {None, 443}:
            raise ValueError()
    except ValueError:
        raise ValueError("Invalid authentication port, account cap, or public URL port") from None
    if not 1024 <= port <= 65535:
        raise ValueError("HILL175_AUTH_PORT must be between 1024 and 65535")
    if not 2 <= cap <= 20:
        raise ValueError("HILL175_MAX_LINKED_ACCOUNTS must be between 2 and 20")
    return mode, port


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--file", type=Path, default=Path("/etc/hill175/hill175.env"))
    parser.add_argument("--expect-mode", choices=["development", "microsoft"])
    parser.add_argument("--print", dest="field", choices=["mode", "port", "bedrock-enabled", "bedrock-port", "packet-replay-enabled", "campus-site-enabled"])
    args = parser.parse_args()
    try:
        values = read_environment(args.file)
        mode, port = validate(values, args.expect_mode)
    except (OSError, UnicodeError, ValueError):
        # Error values can contain credentials (including malformed URLs); never print them.
        print("Authentication environment invalid. Check required keys, format, mode, and file permissions against .env.example.", file=sys.stderr)
        return 1
    fields = {"mode": mode, "port": port,
              "campus-site-enabled": "true" if "HILL175_CAMPUS_SITE_PUBLIC_URL" in values else "false",
              "bedrock-enabled": values.get("HILL175_BEDROCK_ENABLED", "true" if mode == "microsoft" else "false"),
              "bedrock-port": values.get("HILL175_BEDROCK_PORT", "19132"),
              "packet-replay-enabled": values.get("HILL175_PACKET_REPLAY_ENABLED", "false")}
    print(fields[args.field] if args.field else f"Authentication environment valid ({mode}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
