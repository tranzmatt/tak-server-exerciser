#!/usr/bin/env python3
"""Send simulated Cursor on Target position reports to a TAK server."""

import argparse
from datetime import datetime, timedelta, timezone
import math
import random
import socket
import ssl
import sys
import time
import uuid
import xml.etree.ElementTree as ET


def positive_int(value):
    number = int(value)
    if number <= 0:
        raise argparse.ArgumentTypeError("must be greater than zero")
    return number


def finite_float(value):
    number = float(value)
    if not math.isfinite(number):
        raise argparse.ArgumentTypeError("must be finite")
    return number


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True, help="TAK server hostname or address")
    parser.add_argument("--port", type=positive_int, default=8087)
    parser.add_argument("--tls", action="store_true", help="use verified TLS")
    parser.add_argument("--ca-file", help="CA certificate for TLS server verification")
    parser.add_argument("--cert-file", help="TLS client certificate in PEM format")
    parser.add_argument("--key-file", help="TLS client private key in PEM format")
    parser.add_argument("--count", type=positive_int, default=10, help="total events to send")
    parser.add_argument("--clients", type=positive_int, default=5, help="simulated entity count")
    parser.add_argument("--interval", type=finite_float, default=1.0, help="seconds between events")
    parser.add_argument("--lat", type=finite_float, default=0.0, help="center latitude")
    parser.add_argument("--lon", type=finite_float, default=0.0, help="center longitude")
    parser.add_argument("--stale-seconds", type=positive_int, default=120)
    parser.add_argument("--timeout", type=finite_float, default=10.0, help="socket timeout in seconds")
    parser.add_argument("--seed", type=int, help="seed for reproducible positions")
    args = parser.parse_args(argv)
    if args.port > 65535:
        parser.error("--port must be between 1 and 65535")
    if args.interval < 0:
        parser.error("--interval must not be negative")
    if args.timeout <= 0:
        parser.error("--timeout must be greater than zero")
    if not -90 <= args.lat <= 90 or not -180 <= args.lon <= 180:
        parser.error("latitude must be between -90 and 90 and longitude between -180 and 180")
    if bool(args.cert_file) != bool(args.key_file):
        parser.error("--cert-file and --key-file must be supplied together")
    if not args.tls and (args.ca_file or args.cert_file or args.key_file):
        parser.error("--ca-file, --cert-file and --key-file require --tls")
    return args


def make_event(uid, callsign, lat, lon, stale_seconds):
    now = datetime.now(timezone.utc)

    def timestamp(value):
        return value.strftime("%Y-%m-%dT%H:%M:%S.%fZ")

    event = ET.Element("event", {
        "version": "2.0", "uid": uid, "type": "a-f-G-U-C",
        "time": timestamp(now), "start": timestamp(now),
        "stale": timestamp(now + timedelta(seconds=stale_seconds)), "how": "m-g",
    })
    ET.SubElement(event, "point", {
        "lat": f"{lat:.6f}", "lon": f"{lon:.6f}",
        "hae": "0", "ce": "9999999", "le": "9999999",
    })
    detail = ET.SubElement(event, "detail")
    ET.SubElement(detail, "contact", {"callsign": callsign})
    return ET.tostring(event, encoding="utf-8") + b"\n"


def run(args):
    context = None
    if args.tls:
        context = ssl.create_default_context(cafile=args.ca_file)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        if args.cert_file:
            context.load_cert_chain(args.cert_file, args.key_file)

    rng = random.Random(args.seed)
    prefix = f"exerciser-{uuid.uuid4()}"
    with socket.create_connection((args.host, args.port), timeout=args.timeout) as connection:
        if context:
            connection = context.wrap_socket(connection, server_hostname=args.host)
        with connection:
            for index in range(args.count):
                client = index % args.clients + 1
                lat = max(-90, min(90, args.lat + rng.uniform(-0.001, 0.001)))
                lon = (args.lon + rng.uniform(-0.001, 0.001) + 180) % 360 - 180
                connection.sendall(make_event(
                    f"{prefix}-{client}", f"Exerciser-{client}", lat, lon, args.stale_seconds
                ))
                if index + 1 < args.count:
                    time.sleep(args.interval)
    print(f"Sent {args.count} events to {args.host}:{args.port}")


def main(argv=None):
    args = parse_args(argv)
    try:
        run(args)
    except (OSError, ValueError, OverflowError) as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nInterrupted", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
