# IsoVista Frontend

Vue 3 and Vite frontend for experiment configuration, run monitoring, bug lists, G6 counterexample graphs, and ECharts profiles.

## Prerequisites

- Node.js 24 and npm
- The FastAPI backend started from the repository root as described in [ROADMAP.md](../ROADMAP.md)

The backend URL is read from `VITE_BACKEND_URL`. The current `.env` uses:

```dotenv
VITE_BACKEND_URL=http://127.0.0.1:8000/
```

Use a URL reachable from the browser. Do not put database credentials in frontend environment files.

## Commands

Run these commands from `frontend/`:

```bash
# Install the locked dependency versions
npm ci

# Start the Vite development server
npm run dev

# Create a production build
npm run build

# Preview the production build locally
npm run preview
```

## Browser smoke tests

With the locked dependencies installed, run these commands from `frontend/`:

```bash
npx playwright install --only-shell chromium
npm run build
npm run test:browser
```

The tests start a local preview of `dist/` and serve fixed archive API responses inside Chromium. They cover the archived run charts, direct navigation from run results to counterexample graphs, the counterexample cycle and full graph, original DOT download when the graph has no preview, and catalog-driven built-in fixture submission. The frontend CI job runs the same tests after building and saves traces for failures.

To exercise the real upload, queue, checker, and archive flow, [start a disposable Docker container](../README.md#run-this-checkout-with-docker) and run `npm run test:docker-web`. The tests upload SI and SER fixtures plus malformed input and also run a built-in regression fixture from `/packaged_histories`, verifying the archived bytes, SHA-256, DOT downloads, and direct `RunView` → `BugView` navigation. Set `ISOVISTA_WEB_URL` if the container's frontend is published at an address other than `http://127.0.0.1:8080`. The container's `VITE_BACKEND_URL` must be reachable from the browser.

Docker Image CI tests the candidate image before updating the `main` tag. Pull requests use an image artifact, and pushes to main use the candidate digest in GHCR. To test the same upload and both downloads without publishing, run `gh workflow run docker-image.yml --ref main` in the target repository. Both jobs check the loaded image ID before testing. A failed run records container logs and uploads any available Playwright traces.

## Code map

- `src/features/configuration/` handles configuration and history upload.
- `src/features/runs/` shows run status, checker results, logs and downloads. [runCharts.js](src/features/runs/runCharts.js) owns the five runtime and profile charts, including unit conversion and refresh.
- `src/features/bugs/` shows and annotates counterexamples.
- `src/components/` contains shared navigation. `src/api/` and `src/utils/` contain HTTP and browser utilities.
- `src/api/api.js`: backend endpoint wrappers.
- `src/utils/request.js`: Axios instance and backend base URL.

When changing an API or graph DTO, update the backend producer and all consuming components together. Run `npm run build` after frontend changes; a production build does not replace API or Web end-to-end smoke testing.
