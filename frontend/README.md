# IsoVista frontend

## Prerequisites

Start the [matching backend and JAR](../ROADMAP.md) from the repository root. Use Node.js 24 in `frontend/`. To change the [browser-facing API](.env), set `VITE_BACKEND_URL` in `.env.local` before starting Vite or building. Keep credentials out of the client bundle.

## Commands

```sh
npm ci
npm run dev
```

Use `npm run preview` after a production build to inspect it manually.

## Browser smoke tests

```sh
node --test "src/**/*.test.js"
npm run build
npx playwright install --only-shell chromium
npm run test:browser
```

[Browser tests](tests/browser/archive.spec.js) start their own preview of `dist/` and stub the API. For uploads, queueing and archive integrity, start a [disposable container](../README.md#run-this-checkout-with-docker) and run `npm run test:docker-web`. Override `ISOVISTA_WEB_URL` for a UI outside `http://127.0.0.1:8080`. [Docker CI](../.github/workflows/docker-image.yml) runs the [same checks](tests/docker/history-upload.spec.js) on the candidate image.

## Code map

See [interaction conventions](DESIGN.md) before adding a control or status.

| Change | Reuse |
| --- | --- |
| Navigation and shared widgets | [Routes](src/router/index.js), [sidebar](src/components/Sidebar/Sidebar.vue), [Element Plus registration](src/main.js) |
| API and files | [FastAPI](../backend/main.py), [Vue endpoints](src/api/api.js), [Axios](src/utils/request.js), [saveDownload](src/utils/download.js) |
| Setup and input selection | [Configuration](src/features/configuration/Configuration.vue), [checker options and saved settings](src/features/configuration/options.js) |
| Queue and metrics | [Run views](src/features/runs/), [status and bug matching](src/features/runs/runStatus.js), [ECharts units and lifecycle](src/features/runs/runCharts.js) |
| Counterexamples | [Bug list and G6 graph](src/features/bugs/), [cycle selection and TikZ](src/features/bugs/graphPresentation.js) |
