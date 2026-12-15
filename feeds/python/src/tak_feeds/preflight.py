"""Decide which feeds can run, before any of them is started."""

from __future__ import annotations

import os
from dataclasses import dataclass, field

from .config import Config
from .feeds import REGISTRY
from .keys import load_keys


@dataclass
class FeedStatus:
    name: str
    ready: bool
    detail: str          # why it is ready / skipped, safe to print (never contains a key)


@dataclass
class Plan:
    statuses: list[FeedStatus] = field(default_factory=list)
    key_sources: dict[str, str | None] = field(default_factory=dict)

    @property
    def enabled(self) -> list[str]:
        return [s.name for s in self.statuses if s.ready]


def wanted_key_names(cfg: Config) -> set[str]:
    names = {cls.key_env for cls in REGISTRY.values() if cls.key_env}
    for name, opts in cfg.feeds.items():
        if opts.get("api_key_env"):
            names.add(str(opts["api_key_env"]))
    if cfg.server.p12_file:
        names.add(cfg.server.p12_password_env)
    return names


def make_plan(cfg: Config, strict: bool = False, environ=None) -> Plan:
    """Look at keys and config, and say what will run. ``strict`` raises instead of skipping."""
    environ = os.environ if environ is None else environ
    keys_file = cfg.keys.file
    plan = Plan(key_sources=load_keys(wanted_key_names(cfg), keys_file, environ))
    configured = cfg.feeds
    for name in (list(configured) if configured else list(REGISTRY)):
        if name not in REGISTRY:
            raise ValueError(f"unknown feed {name!r}; available: {', '.join(REGISTRY)}")
        cls, opts = REGISTRY[name], configured.get(name, {})
        if not opts.get("enabled", True):
            plan.statuses.append(FeedStatus(name, False, "disabled in config"))
            continue
        key_env = opts.get("api_key_env", cls.key_env)
        if key_env and not environ.get(key_env):
            if strict:
                raise ValueError(f"feed {name!r} needs {key_env} (not found in the environment"
                                 f"{' or ' + keys_file if keys_file else ''})")
            hint = "" if keys_file else "; set it, or point [keys] file at a file that defines it"
            plan.statuses.append(FeedStatus(name, False, f"{key_env} not found{hint}"))
            continue
        src = plan.key_sources.get(key_env) if key_env else None
        plan.statuses.append(FeedStatus(name, True, f"{key_env} from {'keys file' if src == 'file' else 'environment'}"
                                        if key_env else "no key needed"))
    return plan
