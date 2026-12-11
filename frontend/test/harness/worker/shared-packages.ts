// Resets for state that specs leave in packages that stay loaded: the canvas
// mocks, and the focus and clipboard of the document.
import { currentWindow } from "./dom.ts";
import { tryTo } from "./properties.ts";

type MockFunction = ((...args: unknown[]) => unknown) & {
  _isMockFunction?: boolean;
  mock?: { calls: unknown[] };
  mockClear?: () => void;
  getMockImplementation?: () => ((...args: unknown[]) => unknown) | undefined;
  mockImplementation?: (
    implementation: (...args: unknown[]) => unknown,
  ) => void;
};
type GetContext = HTMLCanvasElement["getContext"] & {
  remembersContexts?: boolean;
};

// The chart library keeps one canvas context for measuring text. Its methods
// are mocks from jest-canvas-mock, and a spec's resetAllMocks strips their
// implementations. Each context's mocks are remembered as it is handed out.
// Their implementations go back between files, and right after a reset for a
// context of an earlier file that the running file has not used.
type CanvasMock = {
  mock: WeakRef<MockFunction>;
  implementation: (...args: unknown[]) => unknown;
  context: WeakRef<object>;
};

const canvasMocks: CanvasMock[] = [];
const rememberedContexts = new WeakSet<object>();
let earlierFileCanvasMockCount = 0;
let contextsUsedInFile = new WeakSet<object>();

export function rememberCanvasMocks(): void {
  const prototype = currentWindow().HTMLCanvasElement.prototype;
  const getContext: GetContext = prototype.getContext;
  if (typeof getContext !== "function" || getContext.remembersContexts) {
    return;
  }
  const remembering: GetContext = Object.assign(
    function (this: HTMLCanvasElement, ...args: Parameters<GetContext>) {
      const context = getContext.apply(this, args);
      rememberContext(context);
      return context;
    },
    getContext,
    { remembersContexts: true },
  );
  prototype.getContext = remembering;
}

export function restoreCanvasMocks(): void {
  let kept = 0;
  for (const entry of canvasMocks) {
    const mock = entry.mock.deref();
    if (!mock) {
      continue;
    }
    if (!mock.getMockImplementation?.()) {
      mock.mockImplementation?.(entry.implementation);
    }
    // The calls tell which contexts the next file uses.
    mock.mockClear?.();
    canvasMocks[kept] = entry;
    kept += 1;
  }
  canvasMocks.length = kept;
  earlierFileCanvasMockCount = kept;
  contextsUsedInFile = new WeakSet();
}

/**
 * Under jest a package loads again for each file, and makes its context when
 * the file first uses it. jest.resetAllMocks strips a context that the file
 * has used, and does not reach one that the file has yet to make. So a context
 * that a package kept from an earlier file gets its implementations back,
 * unless the running file has used it.
 */
export function resetAllMocksKeepingUnusedCanvasContexts(
  resetAllMocks: () => void,
): void {
  noteCanvasContextsUsedInFile();
  resetAllMocks();
  const earlierFileMocks = canvasMocks.slice(0, earlierFileCanvasMockCount);
  for (const { mock, implementation, context } of earlierFileMocks) {
    const contextObject = context.deref();
    if (contextObject && !contextsUsedInFile.has(contextObject)) {
      mock.deref()?.mockImplementation?.(implementation);
    }
  }
}

/**
 * jsdom leaves activeElement pointing at a removed node, and user-event then
 * refuses to focus anything in the next file.
 */
export function resetFocus(): void {
  const { document } = currentWindow();
  if (document.activeElement === document.body) {
    return;
  }
  if (Object.getOwnPropertyDescriptor(document, "activeElement")) {
    tryTo(() => Reflect.deleteProperty(document, "activeElement"));
  }
}

/**
 * user-event installs a getter-only navigator.clipboard, and a setup file
 * assigns to that property, so running the setup files again throws unless
 * it is dropped.
 */
export function resetClipboard(): void {
  const { navigator } = currentWindow();
  const descriptor = Object.getOwnPropertyDescriptor(navigator, "clipboard");
  if (descriptor && (descriptor.get || descriptor.writable === false)) {
    tryTo(() => Reflect.deleteProperty(navigator, "clipboard"));
  }
}

/**
 * The calls of a mock tell whether the file used its context, and
 * jest.clearAllMocks empties them, so the use is noted first.
 */
export function noteCanvasContextsUsedInFile(): void {
  for (const { mock, context } of canvasMocks.slice(
    0,
    earlierFileCanvasMockCount,
  )) {
    const contextObject = context.deref();
    if (contextObject && (mock.deref()?.mock?.calls.length ?? 0) > 0) {
      contextsUsedInFile.add(contextObject);
    }
  }
}

function rememberContext(context: unknown): void {
  if (
    typeof context !== "object" ||
    context === null ||
    rememberedContexts.has(context)
  ) {
    return;
  }
  rememberedContexts.add(context);
  for (const key of Object.keys(context)) {
    const method: unknown = Reflect.get(context, key);
    if (!isMockFunction(method)) {
      continue;
    }
    const implementation = method.getMockImplementation?.();
    if (implementation) {
      canvasMocks.push({
        mock: new WeakRef(method),
        implementation,
        context: new WeakRef(context),
      });
    }
  }
}

function isMockFunction(value: unknown): value is MockFunction {
  return (
    typeof value === "function" &&
    Reflect.get(value, "_isMockFunction") === true
  );
}
