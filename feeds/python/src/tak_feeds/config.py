"""TOML configuration loading and validation."""

from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

from .feeds.base import Area


class ConfigError(ValueError):
    pass


@dataclass
class ServerConfig:
    host: str = "127.0.0.1"
    port: int = 8089
    protocol: str = "tls"            # "tls" (8089) or "tcp" (8087, unencrypted)
    cert_file: str | None = None     # PEM client certificate (chain)
    key_file: str | None = None      # PEM private key
    p12_file: str | None = None      # alternative to cert_file/key_file
    p12_password_env: str = "TAK_P12_PASSWORD"
    ca_file: str | None = None       # PEM CA(s) used to verify the server
    tls_verify: str = "ca"           # "full" | "ca" (chain only) | "none"
    connect_timeout: float = 10.0


@dataclass
class IdentityConfig:
    callsign: str = "EXERCISER"
    uid: str = "tak-exerciser-1"
    send_pli: bool = True
    pli_interval: float = 30.0


@dataclass
class RunConfig:
    send_rate: float = 50.0          # max CoT events per second
    stats_interval: float = 30.0


@dataclass
class GpsdConfig:
    enabled: bool = False
    host: str = "127.0.0.1"
    port: int = 2947
    radius_km: float = 150.0         # area kept around the live GPS position
    max_age: float = 60.0            # ignore a fix older than this (seconds)


@dataclass
class LocationConfig:
    """A fixed position, used when there is no GPS fix (gpsd off, unreachable, or indoors)."""
    lat: float | None = None
    lon: float | None = None
    radius_km: float = 150.0
    name: str = "Fixed location"


@dataclass
class KeysConfig:
    file: str | None = None          # optional file of NAME=value lines (e.g. ~/.bashrc.keys), parsed not executed


@dataclass
class Config:
    server: ServerConfig = field(default_factory=ServerConfig)
    identity: IdentityConfig = field(default_factory=IdentityConfig)
    run: RunConfig = field(default_factory=RunConfig)
    gpsd: GpsdConfig = field(default_factory=GpsdConfig)
    location: LocationConfig = field(default_factory=LocationConfig)
    keys: KeysConfig = field(default_factory=KeysConfig)
    areas: list[Area] = field(default_factory=list)
    feeds: dict[str, dict] = field(default_factory=dict)  # name -> options


def _section(cls, data: dict, name: str):
    unknown = set(data) - set(cls.__dataclass_fields__)
    if unknown:
        raise ConfigError(f"[{name}] unknown keys: {', '.join(sorted(unknown))}")
    return cls(**data)


def _num(value, what: str, lo: float, hi: float) -> float:
    try:
        v = float(value)
    except (TypeError, ValueError):
        raise ConfigError(f"{what} must be a number, got {value!r}") from None
    if not lo <= v <= hi:
        raise ConfigError(f"{what} must be between {lo:g} and {hi:g}, got {v:g}")
    return v


def parse_config(raw: dict, base_dir: Path | None = None, location: dict | None = None,
                 environ: dict | None = None) -> Config:
    """`location` (from the command line) and TAK_LAT/TAK_LON/TAK_RADIUS_KM in `environ` (default: os.environ)
    override the [location] section, command line first."""
    base_dir = base_dir or Path.cwd()
    environ = os.environ if environ is None else environ
    cfg = Config(
        server=_section(ServerConfig, raw.get("server", {}), "server"),
        identity=_section(IdentityConfig, raw.get("identity", {}), "identity"),
        run=_section(RunConfig, raw.get("run", {}), "run"),
        gpsd=_section(GpsdConfig, raw.get("gpsd", {}), "gpsd"),
        location=_section(LocationConfig, raw.get("location", {}), "location"),
        keys=_section(KeysConfig, raw.get("keys", {}), "keys"),
        feeds={k: dict(v) for k, v in raw.get("feeds", {}).items()},
    )
    s = cfg.server
    if s.protocol not in ("tls", "tcp"):
        raise ConfigError("server.protocol must be 'tls' or 'tcp'")
    if s.tls_verify not in ("full", "ca", "none"):
        raise ConfigError("server.tls_verify must be 'full', 'ca' or 'none'")
    if s.p12_file and (s.cert_file or s.key_file):
        raise ConfigError("use either server.p12_file or cert_file/key_file, not both")
    if bool(s.cert_file) != bool(s.key_file):
        raise ConfigError("server.cert_file and server.key_file must be set together")
    for attr in ("cert_file", "key_file", "p12_file", "ca_file"):
        val = getattr(s, attr)
        if val:
            p = Path(val).expanduser()
            setattr(s, attr, str(p if p.is_absolute() else base_dir / p))

    if cfg.keys.file:
        cfg.keys.file = str(Path(cfg.keys.file).expanduser())

    for i, a in enumerate(raw.get("area", [])):
        try:
            area = Area(
                name=str(a.get("name", f"area{i + 1}")),
                lat=float(a["lat"]),
                lon=float(a["lon"]),
                radius_km=float(a.get("radius_km", 100)),
            )
        except KeyError as exc:
            raise ConfigError(f"[[area]] #{i + 1} is missing {exc}") from exc
        if not -90 <= area.lat <= 90 or not -180 <= area.lon <= 180 or area.radius_km <= 0:
            raise ConfigError(f"[[area]] {area.name!r} has invalid lat/lon/radius_km")
        cfg.areas.append(area)
    if cfg.gpsd.radius_km <= 0:
        raise ConfigError("gpsd.radius_km must be positive")
    loc = cfg.location
    env = {k: environ[k] for k in ("TAK_LAT", "TAK_LON", "TAK_RADIUS_KM") if environ.get(k, "").strip()}
    if "TAK_LAT" in env:
        loc.lat = env["TAK_LAT"]
    if "TAK_LON" in env:
        loc.lon = env["TAK_LON"]
    if "TAK_RADIUS_KM" in env:
        loc.radius_km = env["TAK_RADIUS_KM"]
    for key, value in (location or {}).items():
        if value is not None:
            setattr(loc, key, value)
    if (loc.lat is None) != (loc.lon is None):
        raise ConfigError("a fixed location needs both lat and lon (check [location], --lat/--lon, TAK_LAT/TAK_LON)")
    if loc.lat is not None:
        loc.lat = _num(loc.lat, "location latitude", -90, 90)
        loc.lon = _num(loc.lon, "location longitude", -180, 180)
    loc.radius_km = _num(loc.radius_km, "location radius_km", 0.1, 20000)
    if not cfg.areas and not cfg.gpsd.enabled and loc.lat is None:
        raise ConfigError("no position: set [location] lat/lon (or --lat/--lon), a [[area]], or [gpsd] enabled = true")
    return cfg


def load_config(path: str | Path, location: dict | None = None) -> Config:
    path = Path(path)
    try:
        with path.open("rb") as fh:
            raw = tomllib.load(fh)
    except FileNotFoundError as exc:
        raise ConfigError(f"config file not found: {path}") from exc
    except tomllib.TOMLDecodeError as exc:
        raise ConfigError(f"{path}: {exc}") from exc
    return parse_config(raw, path.resolve().parent, location=location)
