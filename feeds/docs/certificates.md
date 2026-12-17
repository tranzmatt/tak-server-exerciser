# Setting up a client certificate for tak-feeds

A TAK Server only accepts streaming connections (port 8089) from clients that present a **client
certificate** it issued, a bit like a keycard. `tak-feeds` needs its own card. Do **not** reuse the
`admin` certificate: it can do everything on the server, and it ends up copied around.

This guide creates a dedicated, non-admin certificate called `exerciser` on a TAK Server you
administer, and points `tak-feeds` at it. It takes about five minutes.

You need: shell access to the machine running TAK Server, and the TAK Server's own CA (created when
you installed it). If you are standing up a new test server, install it first by following the
TAK Server documentation, then come back here.

## 1. Create the certificate (on the TAK Server)

TAK ships a script for this, `makeCert.sh`, in the `certs` folder.

**Docker install** (the container name varies; find it with `docker ps`):

```bash
docker exec -it <takserver-container> bash -c 'cd /opt/tak/certs && ./makeCert.sh client exerciser'
```

**Package install** (RPM or deb), as the `tak` user:

```bash
sudo -u tak bash -c 'cd /opt/tak/certs && ./makeCert.sh client exerciser'
```

It writes `exerciser.p12` (the certificate and its private key together), plus `.pem`, `.jks` and
friends, into `/opt/tak/certs/files/`. If it complains that `ca.pem` is missing, you have not created
the server's certificate authority yet; run `./makeRootCa.sh` and `./makeCert.sh ca intermediate-ca`
first (see TAK Server's own docs).

The `.p12` is protected by a password. TAK's default is `atakatak`. **Change it for anything but a
private lab**:

```bash
openssl pkcs12 -in exerciser.p12 -nodes -passin pass:atakatak \
  | openssl pkcs12 -export -out exerciser.p12 -passout pass:YOUR-NEW-PASSWORD
```

## 2. Tell the server who this certificate is and what it may see

A certificate alone only proves identity. Register it so the server knows which **group** its data
goes to. `__ANON__` is the default public group that every ATAK/WinTAK/iTAK client sees; use a
different group name if you want the test data kept apart.

```bash
# inside the container, or on the host as the tak user
java -jar /opt/tak/utils/UserManager.jar certmod -g __ANON__ /opt/tak/certs/files/exerciser.pem
```

Do not give it `-A` (that makes it an administrator). The command edits
`/opt/tak/UserAuthenticationFile.xml`; TAK Server picks the change up without a restart. A backup
first is a good habit: `cp /opt/tak/UserAuthenticationFile.xml{,.bak}`.

## 3. Copy the certificate to the machine running tak-feeds

You only need two files: the client certificate and the server's CA (so `tak-feeds` can check it is
talking to the right server). Both are in `/opt/tak/certs/files/`. Run these in `feeds/python/` (Docker: in
`feeds/config/`), next to your `config.toml`, because paths in it are relative to that file.

```bash
mkdir -p certs
scp tak-server:/opt/tak/certs/files/exerciser.p12 certs/        # a Docker install: docker cp first
scp tak-server:/opt/tak/certs/files/root-ca.pem certs/
chmod 600 certs/exerciser.p12
```

Docker installs: `docker cp <container>:/opt/tak/certs/files/exerciser.p12 .` gets the file out of the
container first.

These files are private. `.gitignore` already excludes `*.p12` and `*.pem`, and the repository's
secret check will refuse to commit them. Never email or chat a `.p12`.

## 4. Point tak-feeds at it

In `config.toml` (Docker: `config/config.toml`):

```toml
[server]
host = "your-tak-server"
port = 8089
protocol = "tls"
p12_file = "certs/exerciser.p12"      # Docker: "certs/exerciser.p12" relative to /config
ca_file = "certs/root-ca.pem"
tls_verify = "ca"
```

Give it the password through the environment, never in a file you might commit:

```bash
export TAK_P12_PASSWORD='YOUR-PASSWORD'
tak-feeds doctor -c config.toml
```

You want to see `TLS handshake OK (TLSv1.3, client certificate accepted)`. Then
`tak-feeds run -c config.toml` and open a TAK client connected to the same server and group.

## Troubleshooting

| Symptom | Likely cause and fix |
|---|---|
| `handshake failure` / `certificate unknown` | The server does not trust the certificate. It must be signed by the CA in the server's `truststore` (make it with the server's own `makeCert.sh`, not a different CA). |
| `TLS handshake OK` but nothing appears in clients | Wrong group. The certificate was not registered (step 2), or the clients are not in the group you chose. |
| `wrong password or damaged file` | `TAK_P12_PASSWORD` does not match the `.p12` password. |
| `cannot read ...p12: permission denied` (Docker) | The container user cannot read your `0600` file. `export PUID=$(id -u) PGID=$(id -g)` before `docker compose up`. |
| `certificate verify failed: hostname mismatch` | Use `tls_verify = "ca"` (checks the chain, not the name) or connect using a name in the server certificate. |
| Port 8089 refused | The server has no streaming TLS input on 8089; check `CoreConfig.xml` `<input protocol="tls" port="8089">`. |
| Enrollment (port 8446) returns 500 | `/Marti/api/tls/signClient/v2` rejects the request ("CSR validation failed" in `takserver-api.log`). Creating the certificate by hand as above avoids enrollment entirely. |

## Rotating or removing it

Revoke a certificate you no longer want with `./revokeCert.sh exerciser` (in the same `certs` folder),
and remove its entry with
`java -jar /opt/tak/utils/UserManager.jar certmod -D /opt/tak/certs/files/exerciser.pem`.
