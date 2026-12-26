// Packages load once for the life of a worker, where jest loads them again
// for every spec file. This watches them load, so that what they set up
// survives the resets between files and what a file changes in them does not.
import { createRequire } from "node:module";
import path from "node:path";
import vm from "node:vm";

import { mirrorGlobalsOntoWindow } from "./dom.ts";
import { wrapCompile, wrapLoad } from "./node-loader.ts";
import { isProjectSource } from "./project.ts";
import {
  type Descriptors,
  ownDescriptors,
  propertiesOf,
  restoreDescriptors,
  sameDescriptor,
  tryTo,
} from "./properties.ts";
import { globalBaseline } from "./realm.ts";
import { clockIsReal } from "./timers.ts";

/**
 * Packages that bind to the window that is current when they load, such as
 * Testing Library's `screen`. They load again for each spec file, which gets a
 * new window.
 */
export const WINDOW_BOUND_PACKAGES =
  /\/node_modules\/(@testing-library|jest-canvas-mock|leaflet-draw)\//;

// The UI packages stay loaded, and project code can still write onto a
// package's own objects while it loads, as the popover dropdown registration
// does. The package would then keep pointing at one file's copy of that code.
const SHARED_UI_PACKAGES = /\/node_modules\/@mantine\//;

const CLOCK_GLOBALS = [
  "setTimeout",
  "clearTimeout",
  "setInterval",
  "clearInterval",
  "setImmediate",
  "clearImmediate",
  "requestAnimationFrame",
  "cancelAnimationFrame",
  "requestIdleCallback",
  "cancelIdleCallback",
  "Date",
  "performance",
  "queueMicrotask",
];

/**
 * Global keys that a package added while it loaded. They stay between files,
 * because the package will not load again to add them.
 */
export const globalsAddedByPackages = new Set<PropertyKey>();

/**
 * The JavaScript built-ins that a spec file can change, such as a prototype
 * or Math. jest gives each file new ones. Here they are shared and reset
 * between files.
 */
export const BUILT_IN_OBJECTS: object[] = [
  Object,
  Object.prototype,
  Array,
  Array.prototype,
  Function.prototype,
  String,
  String.prototype,
  Number,
  Number.prototype,
  Boolean.prototype,
  Promise,
  Promise.prototype,
  RegExp.prototype,
  Map.prototype,
  Set.prototype,
  Date,
  Date.prototype,
  Math,
  JSON,
  Reflect,
  URL,
  URL.prototype,
  URLSearchParams,
  URLSearchParams.prototype,
];

/**
 * The keys of a built-in that a package added or changed while it loaded.
 * They stay between files, because the package will not load again.
 */
export const builtInKeysOfPackages = new Map<object, Set<PropertyKey>>(
  BUILT_IN_OBJECTS.map((target) => [target, new Set()]),
);

const baseRequire = createRequire(import.meta.url);

type CompiledProjectModule = {
  source: string;
  run: (
    this: unknown,
    exports: unknown,
    require: (id: string) => unknown,
    module: NodeJS.Module,
    __filename: string,
    __dirname: string,
  ) => unknown;
  resolve: NodeJS.RequireResolve;
  extensions: NodeJS.RequireExtensions;
  dirname: string;
};

const REACT_DEV_BUNDLE = /\/react\/cjs\/react\.development\./;
const REACT_INTERNALS_KEY =
  "__CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE";
const REACT_OWNER_STACK_LIMIT = 10000;
const REACT_DOM_DEV_BUNDLE =
  /\/react-dom\/cjs\/react-dom-client\.development\./;
const MANTINE_CSS_VARS_RESOLVER =
  /\/@mantine\/core\/cjs\/core\/MantineProvider\/MantineCssVariables\/default-css-variables-resolver\.cjs$/;
const MANTINE_REMOVE_DEFAULT_VARS =
  /\/@mantine\/core\/cjs\/core\/MantineProvider\/MantineCssVariables\/remove-default-variables\.cjs$/;
const MANTINE_CONVERT_CSS_VARS =
  /\/@mantine\/core\/cjs\/core\/MantineProvider\/convert-css-variables\/convert-css-variables\.cjs$/;
const MANTINE_CACHE_LIMIT = 64;

const compiledProjectModules = new Map<string, CompiledProjectModule>();
const sharedPackagesToRecord: NodeJS.Module[] = [];
const sharedPackageBaselines: Array<[object, Descriptors]> = [];
const recordedExports = new WeakSet<object>();
let packageLoadDepth = 0;
let requireDepth = 0;
let packagesLoadedSinceMirror = true;

export function watchPackageLoading(): void {
  wrapCompile(
    (compile) =>
      function (content, filename, ...rest) {
        if (isProjectSource(filename)) {
          return compileProjectSource(this, content, filename);
        }
        const result = compilePackage(() =>
          REACT_DOM_DEV_BUNDLE.test(filename)
            ? compileWithoutReactUserTiming(() =>
                compile.call(this, content, filename, ...rest),
              )
            : compile.call(this, content, filename, ...rest),
        );
        if (REACT_DEV_BUNDLE.test(filename)) {
          disableReactOwnerStacks(this.exports);
        }
        memoizeMantineCssVariables(filename, this.exports);
        // A package that loads again for each file needs no baseline, and one
        // would keep every old copy of it alive.
        if (
          SHARED_UI_PACKAGES.test(filename) &&
          !WINDOW_BOUND_PACKAGES.test(filename)
        ) {
          sharedPackagesToRecord.push(this);
        }
        return result;
      },
  );

  wrapLoad(
    (load) =>
      function (request, parent, isMain) {
        requireDepth += 1;
        try {
          return load.call(this, request, parent, isMain);
        } finally {
          // A package's exports are recorded as they are when control first
          // comes back to project code.
          if (
            sharedPackagesToRecord.length > 0 &&
            parent?.filename &&
            isProjectSource(parent.filename)
          ) {
            recordSharedPackageExports();
          }
          requireDepth -= 1;
          if (requireDepth === 0 && packagesLoadedSinceMirror) {
            packagesLoadedSinceMirror = false;
            mirrorGlobalsOntoWindow();
          }
        }
      },
  );
}

/**
 * Makes everything on the global object readable from a new window.
 */
export function mirrorGlobalsAgain(): void {
  packagesLoadedSinceMirror = false;
  mirrorGlobalsOntoWindow();
}

/**
 * Puts back the exports of the shared UI packages as they were when they
 * loaded.
 */
export function restoreSharedPackages(): void {
  for (const [target, baseline] of sharedPackageBaselines) {
    restoreDescriptors(target, baseline, { removeAdded: true });
  }
}

function compilePackage<T>(compile: () => T): T {
  packagesLoadedSinceMirror = true;
  // A package that loads inside another one's load is covered by the outer
  // comparison.
  const isOutermost = packageLoadDepth === 0;
  packageLoadDepth += 1;
  const keysBefore = isOutermost ? new Set(Reflect.ownKeys(globalThis)) : null;
  const builtInsBefore = isOutermost
    ? BUILT_IN_OBJECTS.map((target) => ownDescriptors(target))
    : null;
  // A package keeps whatever clock functions it reads while it loads
  // (Mantine's `const raf = window.requestAnimationFrame`), so it must not
  // load under a spec's fake clock.
  const fakeClock = clockIsReal() ? [] : swapInRealClock();
  try {
    return compile();
  } finally {
    for (const [name, descriptor] of fakeClock) {
      Object.defineProperty(globalThis, name, descriptor);
    }
    packageLoadDepth -= 1;
    if (keysBefore) {
      for (const key of Reflect.ownKeys(globalThis)) {
        if (!keysBefore.has(key)) {
          globalsAddedByPackages.add(key);
        }
      }
    }
    if (builtInsBefore) {
      noteBuiltInKeysOfPackage(builtInsBefore);
    }
  }
}

function noteBuiltInKeysOfPackage(before: Descriptors[]): void {
  BUILT_IN_OBJECTS.forEach((target, index) => {
    const keysOfPackages = builtInKeysOfPackages.get(target);
    for (const key of Reflect.ownKeys(target)) {
      const previous = before[index].get(key);
      const current = Object.getOwnPropertyDescriptor(target, key);
      if (!previous || !sameDescriptor(current, previous)) {
        keysOfPackages?.add(key);
      }
    }
  });
}

// Puts the real clock globals in place and returns the fake ones they
// replaced.
function swapInRealClock(): Array<[string, PropertyDescriptor]> {
  const fake: Array<[string, PropertyDescriptor]> = [];
  for (const name of CLOCK_GLOBALS) {
    const real = globalBaseline.get(name);
    const current = Object.getOwnPropertyDescriptor(globalThis, name);
    if (!real || !current || sameDescriptor(current, real)) {
      continue;
    }
    fake.push([name, current]);
    Object.defineProperty(globalThis, name, real);
  }
  return fake;
}

function recordSharedPackageExports(): void {
  for (const loaded of sharedPackagesToRecord.splice(0)) {
    for (const value of exportedValues(loaded.exports)) {
      if (recordedExports.has(value)) {
        continue;
      }
      recordedExports.add(value);
      tryTo(() => sharedPackageBaselines.push([value, ownDescriptors(value)]));
    }
  }
}

// The module object and its named exports, where they are objects.
function exportedValues(moduleExports: unknown): object[] {
  const values: unknown[] = [moduleExports];
  if (isObject(moduleExports)) {
    tryTo(() => {
      for (const key of Object.keys(moduleExports)) {
        values.push(Reflect.get(moduleExports, key));
      }
    });
  }
  return values.filter(isObject);
}

function isObject(value: unknown): value is object {
  return (
    value !== null && (typeof value === "object" || typeof value === "function")
  );
}

// Compiling a project file once per worker avoids V8 re-parsing on every spec
// file after project modules are evicted from require.cache. Each execution
// gets a require backed by moduleObject.require so child modules attach to
// moduleObject and are released on eviction.
function compileProjectSource(
  moduleObject: NodeJS.Module,
  content: string,
  filename: string,
): unknown {
  let compiled = compiledProjectModules.get(filename);
  if (!compiled || compiled.source !== content) {
    // vm.compileFunction returns a callable matching the 5 CommonJS wrapper params
    const run = vm.compileFunction(
      content,
      ["exports", "require", "module", "__filename", "__dirname"],
      { filename },
    ) as CompiledProjectModule["run"];
    const fileRequire = createRequire(filename);
    compiled = {
      source: content,
      run,
      resolve: fileRequire.resolve,
      extensions: fileRequire.extensions,
      dirname: path.dirname(filename),
    };
    compiledProjectModules.set(filename, compiled);
  }
  const moduleRequire = Object.assign(
    (id: string): unknown => moduleObject.require(id),
    {
      resolve: compiled.resolve,
      cache: baseRequire.cache,
      extensions: compiled.extensions,
      main: baseRequire.main,
    },
  );
  return compiled.run.call(
    moduleObject.exports,
    moduleObject.exports,
    moduleRequire,
    moduleObject,
    filename,
    compiled.dirname,
  );
}

function disableReactOwnerStacks(moduleExports: unknown): void {
  if (!isObject(moduleExports)) {
    return;
  }
  const internals: unknown = Reflect.get(moduleExports, REACT_INTERNALS_KEY);
  if (!isObject(internals)) {
    return;
  }
  // React 19 captures an Error stack and console.createTask on every jsx()
  // call up to 10,000 times per render. Pinning the counter skips that work
  // while keeping all dev warnings intact.
  Object.defineProperty(internals, "recentlyCreatedOwnerStacks", {
    get: () => REACT_OWNER_STACK_LIMIT,
    set: () => {},
    configurable: true,
    enumerable: true,
  });
}

// Under jest's jsdom environment window.performance.measure is undefined, so
// React 19 disables DevTools performance tracks. Hide Node's measure and
// createTask while react-dom loads so it does not diff and structuredClone
// component props on every render.
function compileWithoutReactUserTiming<T>(compile: () => T): T {
  const originalMeasure = Object.getOwnPropertyDescriptor(
    performance,
    "measure",
  );
  const originalCreateTask = Object.getOwnPropertyDescriptor(
    console,
    "createTask",
  );
  Object.defineProperty(performance, "measure", {
    value: undefined,
    configurable: true,
    writable: true,
  });
  if (originalCreateTask) {
    Object.defineProperty(console, "createTask", {
      value: undefined,
      configurable: true,
      writable: true,
    });
  }
  try {
    return compile();
  } finally {
    if (originalMeasure) {
      Object.defineProperty(performance, "measure", originalMeasure);
    } else {
      Reflect.deleteProperty(performance, "measure");
    }
    if (originalCreateTask) {
      Object.defineProperty(console, "createTask", originalCreateTask);
    }
  }
}

// Detached MeasurementProviders roots re-run Mantine's CSS variable generator
// with the same theme on every table mount. Memoizing the pure resolver and
// stringifier keeps identical <style> output while skipping repeated work.
function memoizeMantineCssVariables(
  filename: string,
  moduleExports: unknown,
): void {
  if (!isObject(moduleExports)) {
    return;
  }
  const exportsRecord = propertiesOf(moduleExports);
  if (MANTINE_CSS_VARS_RESOLVER.test(filename)) {
    const original = exportsRecord.defaultCssVariablesResolver;
    if (typeof original === "function") {
      const cache = new Map<string, unknown>();
      exportsRecord.defaultCssVariablesResolver = (theme: unknown): unknown => {
        const key = themeCacheKey(theme);
        if (key === null) {
          return original(theme);
        }
        if (cache.has(key)) {
          return cache.get(key);
        }
        const resolved: unknown = original(theme);
        if (cache.size >= MANTINE_CACHE_LIMIT) {
          cache.clear();
        }
        cache.set(key, resolved);
        return resolved;
      };
    }
  } else if (MANTINE_REMOVE_DEFAULT_VARS.test(filename)) {
    const original = exportsRecord.removeDefaultVariables;
    if (typeof original === "function") {
      const cache = new WeakMap<object, unknown>();
      exportsRecord.removeDefaultVariables = (input: unknown): unknown => {
        if (!isObject(input)) {
          return original(input);
        }
        if (cache.has(input)) {
          return cache.get(input);
        }
        const cleaned: unknown = original(input);
        cache.set(input, cleaned);
        return cleaned;
      };
    }
  } else if (MANTINE_CONVERT_CSS_VARS.test(filename)) {
    const original = exportsRecord.convertCssVariables;
    if (typeof original === "function") {
      const cache = new WeakMap<object, Map<string, unknown>>();
      exportsRecord.convertCssVariables = (
        input: unknown,
        selectorOverride?: string,
      ): unknown => {
        if (!isObject(input)) {
          return original(input, selectorOverride);
        }
        const selectorKey = selectorOverride ?? "";
        let bySelector = cache.get(input);
        if (bySelector?.has(selectorKey)) {
          return bySelector.get(selectorKey);
        }
        const css: unknown = original(input, selectorOverride);
        if (!bySelector) {
          bySelector = new Map();
          cache.set(input, bySelector);
        }
        bySelector.set(selectorKey, css);
        return css;
      };
    }
  }
}

function themeCacheKey(theme: unknown): string | null {
  if (!isObject(theme)) {
    return null;
  }
  const rest: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(propertiesOf(theme))) {
    if (key !== "components" && key !== "fn") {
      rest[key] = value;
    }
  }
  try {
    return JSON.stringify(rest);
  } catch {
    return null;
  }
}
