# `__CUSTOM_VIZ_NAME__`

A custom visualization plugin for [Metabase](https://www.metabase.com).

## Getting Started

### Install dependencies and start developing

```bash
npm install
npm run dev        # Watch mode — rebuilds and hot-reloads on changes
```

### Build and package for upload

```bash
npm run build      # Compiles src/ → dist/, then packages it into a .tgz
```

`npm run build` writes `<name>-<version>.tgz` to the project root. Upload that file in
**Admin → Custom visualizations → Add** to register the plugin.

> The packaged archive contains `metabase-plugin.json` plus the build output (`dist/index.js` and any whitelisted `dist/assets/*`). The `dist/` folder does not need to be committed.

### Project structure

```
src/
  index.tsx             # Your visualization code — start here
metabase-plugin.json    # Plugin manifest (name, icon, version)
public/
  assets/
    icon.svg            # Visualization icon (shown in chart type picker)
vite.config.ts          # Build configuration (do not edit)
tsconfig.json
```

---

## Development

To develop against a live Metabase instance with hot-reload:

1. Start Metabase with dev mode enabled:

   ```
   MB_CUSTOM_VIZ_PLUGIN_DEV_MODE_ENABLED=true
   ```

2. Run `npm run dev` — changes will hot-reload automatically in Metabase.

3. In Metabase, go to **Admin → Custom visualizations → Development**.

4. Set the dev server URL to `http://localhost:5174`.

---

## Plugin Manifest (`metabase-plugin.json`)

```json
{
  "name": "__CUSTOM_VIZ_NAME__",
  "icon": "icon.svg",
  "metabase": {
    "version": ">=1.64 <1.66"
  }
}
```

| Field              | Description                                                                                        |
| ------------------ | -------------------------------------------------------------------------------------------------- |
| `name`             | Unique identifier for the plugin. Must match the `id` returned by your visualization factory.      |
| `icon`             | Path to the visualization icon (SVG recommended). Served automatically.                            |
| `metabase.version` | Semver range of compatible Metabase versions (e.g. `">=1.64 <1.66"`). Keep it closed on both ends. |
| `sdk.version`      | Written automatically at pack time — no need to set it by hand.                                    |

---

## Defining a Visualization

Your `src/index.tsx` exports a factory function that receives helpers and returns a visualization definition:

```tsx
import type { CreateCustomVisualization } from "@metabase/custom-viz";

type Settings = {
  myOption?: string;
};

const createVisualization: CreateCustomVisualization<Settings> = ({
  defineSetting,
  locale,
}) => {
  const VisualizationComponent = ({ series, settings, width, height }) => {
    // Render your visualization using React
    return <div>{/* ... */}</div>;
  };

  return {
    getName: () => "__CUSTOM_VIZ_DISPLAY_NAME__",
    minSize: { width: 2, height: 2 },
    defaultSize: { width: 6, height: 4 },
    checkRenderable(series, settings) {
      // Throw an error if the visualization cannot be rendered
      if (series.length === 0) {
        throw new Error("No data");
      }
    },
    settings: {
      myOption: defineSetting({
        id: "myOption",
        title: "My option",
        widget: "input",
      }),
    },
    VisualizationComponent,
  };
};

export default createVisualization;
```

### Visualization definition properties

| Property                       | Type                                | Description                                                                                                                                                     |
| ------------------------------ | ----------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `getName()`                    | `() => string`                      | Optional. Display name shown in the chart type picker. Defaults to `name` from `metabase-plugin.json`.                                                          |
| `minSize`                      | `{ width, height }`                 | Minimum dashboard grid size.                                                                                                                                    |
| `defaultSize`                  | `{ width, height }`                 | Default dashboard grid size.                                                                                                                                    |
| `noHeader`                     | `boolean`                           | When `true`, hides the default card title/description header.                                                                                                   |
| `canSavePng`                   | `boolean`                           | Set to `false` to disable PNG export for this visualization.                                                                                                    |
| `checkRenderable`              | `(series, settings) => void`        | Optional. Throw here to signal the viz cannot render with the current data or settings; Metabase shows the error message to the user. Omit it to always render. |
| `settings`                     | `Record<string, SettingDefinition>` | Map of setting definitions created by `defineSetting()`.                                                                                                        |
| `VisualizationComponent`       | `React.ComponentType`               | The interactive React component for dashboard/question rendering.                                                                                               |
| `StaticVisualizationComponent` | `React.ComponentType`               | Optional. Component used for email, Slack, and PDF rendering (see below).                                                                                       |

### VisualizationComponent props

| Prop               | Type                                     | Description                                                                              |
| ------------------ | ---------------------------------------- | ---------------------------------------------------------------------------------------- |
| `series`           | `Series`                                 | Query results (rows + column metadata).                                                  |
| `settings`         | `CustomVisualizationSettings<TSettings>` | Resolved visualization settings.                                                         |
| `width`            | `number \| null`                         | Container width in pixels (`null` until first measure — render `null` to avoid a flash). |
| `height`           | `number \| null`                         | Container height in pixels (`null` until first measure).                                 |
| `renderingContext` | `RenderingContext`                       | Host helpers for colors and text measurement (see below).                                |
| `onClick`          | `(clickObject) => void`                  | Call to trigger drill-through actions on a data point.                                   |
| `onHover`          | `(hoverObject?) => void`                 | Call to show a tooltip on a data point.                                                  |

#### `renderingContext`

Host-provided helpers, so measurements and colors match what Metabase renders.

| Field         | Type                                 | Description                                                                                          |
| ------------- | ------------------------------------ | ---------------------------------------------------------------------------------------------------- |
| `getColor`    | `(colorName) => string`              | Resolves a Metabase color name to its current theme value.                                           |
| `measureText` | `(text, style) => { width, height }` | Measures the rendered size of a text string in pixels. `style.family` defaults to the instance font. |
| `fontFamily`  | `string`                             | The font family Metabase is rendering with — use it to style your own markup.                        |
| `colorScheme` | `"light" \| "dark"`                  | The color scheme the visualization is rendered with. `getColor` already resolves against it.         |

### Sandbox limitations

`VisualizationComponent` runs in an isolated sandbox and only sees the `series` and `settings` it is given. The sandbox blocks network access (`fetch`, `XMLHttpRequest`, `WebSocket`), browser storage and cookies, device and credential APIs, browser UI such as `window.open` and dialogs, and any DOM outside the visualization's own container. See [Custom visualization limitations](https://www.metabase.com/docs/latest/developers-guide/custom-visualizations#custom-visualization-limitations) for the full list.

## Visualization Settings

Define settings with the `defineSetting()` helper. Each setting appears in the visualization settings sidebar.

```tsx
settings: {
  threshold: defineSetting({
    id: "threshold",
    title: "Threshold",
    section: "Display",
    widget: "number",
    getDefault: () => 0,
    getProps: () => ({
      placeholder: "Enter threshold",
      options: { isNonNegative: true },
    }),
  }),
},
```

### Setting definition properties

| Property                       | Description                                                                          |
| ------------------------------ | ------------------------------------------------------------------------------------ |
| `id`                           | Unique key, must match the key in `Settings` type.                                   |
| `title`                        | Label shown in the sidebar.                                                          |
| `section`                      | Top-level section (e.g. `"Data"`, `"Display"`, `"Axes"`).                            |
| `group`                        | Sub-heading within a section for grouping related settings.                          |
| `index`                        | Display order within a group.                                                        |
| `inline`                       | When `true`, renders the widget on the same line as `title` (useful for `"toggle"`). |
| `widget`                       | Built-in widget name or a custom React component.                                    |
| `getDefault(series, settings)` | Computes the default value when none is stored.                                      |
| `getValue(series, settings)`   | Always-computed value — overrides stored value on every render.                      |
| `getProps(series, settings)`   | Returns widget-specific props.                                                       |
| `isValid(series, settings)`    | Return `false` to discard a stored value and fall back to `getDefault`.              |
| `readDependencies`             | Ids of your settings that must resolve before this one.                              |
| `writeDependencies`            | Ids of your settings whose current values are persisted when this setting changes.   |
| `eraseDependencies`            | Ids of your settings reset to `null` when this setting changes.                      |
| `persistDefault`               | When `true`, writes the computed default to stored settings on first render.         |

> **Note:** The setting ids `column_settings` and `column` are reserved by Metabase
> (they power the built-in column formatting popover). TypeScript rejects them in your
> `Settings` type, and Metabase ignores setting definitions that use them. To apply
> the formatting people pick in the popover, pass the result of `settings.column?.(col)`
> to `formatValue`.
>
> Metabase stores your settings under `custom:<plugin name>:<setting id>` keys.
> You never see the prefix: `settings`, `onChangeSettings`, and the dependency lists
> use your own ids and can only refer to your own settings. If one of your ids collides
> with a Metabase setting id, your setting shadows Metabase's in `settings`.

### Built-in widgets

| Widget               | `getProps()` return type                                                   | Description              |
| -------------------- | -------------------------------------------------------------------------- | ------------------------ |
| `"input"`            | `{ placeholder? }`                                                         | Text input               |
| `"number"`           | `{ placeholder?, options?: { isInteger?, isNonNegative? } }`               | Numeric input            |
| `"toggle"`           | _(none — omit `getProps`)_                                                 | Boolean toggle           |
| `"radio"`            | `{ options: { name, value }[] }`                                           | Radio button group       |
| `"select"`           | `{ options: { name, value }[], placeholder?, placeholderNoOptions? }`      | Dropdown                 |
| `"segmentedControl"` | `{ options: { name, value }[] }`                                           | Segmented button control |
| `"color"`            | `{ title? }`                                                               | Color picker             |
| `"multiselect"`      | `{ options: { label, value }[], placeholder?, placeholderNoOptions? }`     | Multi-select dropdown    |
| `"field"`            | `{ columns, options: { name, value }[], showColumnSetting? }`              | Single column picker     |
| `"fields"`           | `{ columns, options: { name, value }[], addAnother?, showColumnSetting? }` | Multi-column picker      |

You can also pass a **custom React component** as `widget`. Its props (minus the base props injected by Metabase) are returned by `getProps`.

---

## Using Images

A custom visualization is a single JS bundle — it cannot load separate image files
from the Metabase instance. To use an image, **inline it into your bundle**:

- Draw it as inline `<svg>` (best for icons and simple graphics — this is what the
  generated `src/index.tsx` does), or
- Embed a PNG or JPEG image as a base64 `data:` URL. Static exports (subscriptions, alerts,
  PDFs) render only these two; any other embedded format, including an svg file, fails the
  render:

```tsx
const myImage = "data:image/png;base64,iVBORw0KGgo...";

// ...
return <img src={myImage} alt="My image" />;
```

You can also reference images hosted on your own domain (`<img src="https://example.com/1.png" />`).

> **Note:** The only file served from the instance is the plugin `icon`, declared via
> `"icon"` in the manifest.

---

## Visualization Icon

The icon appears in the chart type picker and elsewhere in the Metabase UI.

- Declared via `"icon"` in `metabase-plugin.json`.
- Default location: `public/assets/icon.svg`.
- **Use `currentColor`** for fill/stroke so the icon adapts to light and dark themes.

```svg
<svg width="16" height="16" viewBox="0 0 16 16" fill="none" xmlns="http://www.w3.org/2000/svg">
  <path d="..." stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/>
</svg>
```

You can also use Metabase CSS variables inside inline SVG for more control:

```svg
<path fill="var(--mb-color-core-brand)" .../>
```

Keep the icon **simple and monochromatic** — avoid gradients and multiple colors.

---

## Static Visualizations (Email / Slack / PDF)

Provide a `StaticVisualizationComponent` to enable rendering in non-interactive contexts: email attachments, Slack previews, and PDF attachments. It must return an `<svg>` root element; any other markup is ignored and the card falls back to a table.

```tsx
import type {
  CreateCustomVisualization,
  CustomStaticVisualizationProps,
} from "@metabase/custom-viz";

const createVisualization: CreateCustomVisualization<Settings> = ({
  defineSetting,
}) => {
  // ...

  const StaticVisualizationComponent = ({
    series,
    settings,
    renderingContext,
    width,
    height,
  }: CustomStaticVisualizationProps<Settings>) => {
    const { getColor, fontFamily } = renderingContext;

    const finalWidth = width ?? 540;
    const finalHeight = height ?? 360;

    return (
      <svg
        width={finalWidth}
        height={finalHeight}
        viewBox={`0 0 ${finalWidth} ${finalHeight}`}
        xmlns="http://www.w3.org/2000/svg"
      >
        {/* Pure rendering — no event handlers */}
      </svg>
    );
  };

  return {
    // ...
    VisualizationComponent,
    StaticVisualizationComponent,
  };
};
```

### Props

| Property           | Type                  | Description                                                                                                                             |
| ------------------ | --------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `series`           | `Series`              | The query result(s) to render.                                                                                                          |
| `settings`         | settings object       | The resolved values of your declared settings.                                                                                          |
| `renderingContext` | `RenderingContext`    | Host helpers for colors and text measurement (see below).                                                                               |
| `width`            | `number \| undefined` | Pixel width of the box to render into (e.g. a dashboard grid cell in a PDF export). Undefined for natural-size rendering (email/Slack). |
| `height`           | `number \| undefined` | Pixel height of the box to render into. Undefined for natural-size rendering.                                                           |

### `renderingContext`

Same shape as the interactive [`renderingContext`](#renderingcontext) above; `colorScheme` is always `"light"` for static exports (email, Slack, and PDF render on a light background).

### GraalJS limitations

Static components run inside a **GraalJS (GraalVM) server-side JavaScript engine**, with no browser behind it:

- Browser globals: `window`, `document`, `navigator`, and `localStorage` exist only as inert stubs so
  libraries load. There is no real DOM to query or measure.
- Network: `fetch` and `XMLHttpRequest` are unavailable.
- Timers: `setTimeout` and `setInterval` never run their callbacks.
- Dynamic imports: `import()`
- React effects: the component renders once, like server-side rendering, so `useEffect` and
  `useLayoutEffect` never run and state never updates. Hooks such as `useMemo` work. Libraries that
  measure the DOM in an effect render empty or incomplete output. Compute values in plain functions
  and render SVG elements.

**Guidelines:**

- Prefer the `width`/`height` props when provided so the chart fills its box (e.g. a dashboard grid
  cell in a PDF export), and fall back to fixed dimensions when they are undefined (email/Slack).
- Avoid external dependencies that rely on browser APIs.
- Inline images as base64 `data:` URLs or inline `<svg>` (see [Using Images](#using-images) above).
- `StaticVisualizationComponent` should be a pure component.
