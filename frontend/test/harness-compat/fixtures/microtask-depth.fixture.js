// Logs how many microtasks in a row that a test body starts run before the
// first afterEach hook. App code that sends a request a few awaits after
// a render depends on this.
let counter = { depth: 0 };

function chain(testCounter, steps) {
  if (steps > 0) {
    queueMicrotask(() => {
      testCounter.depth += 1;
      chain(testCounter, steps - 1);
    });
  }
}

beforeEach(() => {
  counter = { depth: 0 };
});

afterEach(() => {
  // eslint-disable-next-line no-console
  console.log(`microtask depth before afterEach: ${counter.depth}`);
});

test("with a sync body", () => {
  chain(counter, 100);
});

test("with an async body", async () => {
  chain(counter, 100);
});

test("with a body that awaits once", async () => {
  chain(counter, 100);
  await null;
});
