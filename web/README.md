# TickSight web viewer

Open the report link from Minecraft, or choose a saved TickSight JSON file on
the [viewer home page](https://ticksight.anixty.net/). The browser reads a
selected file locally.

Use **Individual** to compare objects, **Aggregate** to compare types, and
**Heatmap** to find expensive locations in the world. Reports recorded with
`calls` include a **Calls** tab. Sampled stack traces appear under **Traces**.

## Build from source

The project pins Node.js 20.14 in `.nvmrc`. From the repository root, run

```sh
cd web
npm ci
npm run build
```

The build writes the static viewer to `web/public/`. From the same `web/`
directory, run `npm start` and open <http://127.0.0.1:8765/> to view reports
on your computer.

## Host a shared viewer

Copy `web/profile-receiver.mjs` and the generated `web/public/` directory side
by side on the host. The receiver uses only Node.js built-in modules and runs
on Node.js 20 or newer. From the deployment directory, start it with the
public HTTP(S) origin of your viewer (scheme, host and optional port).

```sh
node ./profile-receiver.mjs 8765 ./profiles https://profiles.example.com
```

Replace `profiles.example.com` with your domain. Configure your HTTPS reverse
proxy to forward requests to `http://127.0.0.1:8765` and preserve the request
paths.

On the Minecraft server, set the upload endpoint for new recordings.

```text
/ticksight set uploadURL "https://profiles.example.com/v1/add"
```

Visit `https://profiles.example.com/health` to check the proxy connection. The
receiver responds with `ok`.

The receiver accepts gzip-compressed report JSON at `POST /v1/add` (up to
128 MiB uncompressed) and returns a report link on your public origin. It
keeps the latest 32 uploads in `./profiles/`. Anyone with access to a report
link can download its JSON from the viewer or from `GET /v1/get/<UUID>`.

## Source attribution

The viewer is based on tasgon's Observable web interface. See the
[upstream revision and license information](UPSTREAM.md).
