// Logs how many microtasks in a row that a test body or a beforeEach hook
// starts run before the next hook or the body. App code that sends a request a few awaits after a render
// depends on this.
let counter = { depth: 0 };

function chain(testCounter, steps) {
  if (steps > 0) {
    queueMicrotask(() => {
      testCounter.depth += 1;
      chain(testCounter, steps - 1);
    });
  }
}

function logDepthAt(hook) {
  return () => {
    // eslint-disable-next-line no-console
    console.log(`microtask depth at ${hook}: ${counter.depth}`);
  };
}

beforeEach(() => {
  counter = { depth: 0 };
});

afterEach(logDepthAt("the top-level afterEach"));

test("with a sync body", () => {
  chain(counter, 500);
});

test("with an async body", async () => {
  chain(counter, 500);
});

test("with a body that awaits once", async () => {
  chain(counter, 500);
  await null;
});

describe("a block with two afterEach hooks", () => {
  afterEach(logDepthAt("the first afterEach of a block"));
  afterEach(logDepthAt("the second afterEach of a block"));

  test("with a sync body", () => {
    chain(counter, 500);
  });
});

describe("a block with two beforeEach hooks", () => {
  beforeEach(() => {
    chain(counter, 500);
  });
  beforeEach(logDepthAt("the second beforeEach of a block"));

  test("logs the depth at its body", () => {
    logDepthAt("the body after two beforeEach hooks")();
  });
});

test("with a body that throws", () => {
  chain(counter, 500);
  throw new Error("thrown on purpose");
});
