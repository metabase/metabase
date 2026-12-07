import { render } from "@testing-library/react";
import * as React from "react";

import { type HostReact, withReactPolyfills } from "./polyfill-host-react";

const {
  useEffectEvent: _useEffectEvent,
  Activity: _Activity,
  ...reactWithoutNewApis
} = React;

const createHostReact = (version: string): HostReact => ({
  ...reactWithoutNewApis,
  version,
});

const { useEffectEvent: useEffectEventPolyfill } = withReactPolyfills(
  createHostReact("19.1.1"),
);

describe("withReactPolyfills", () => {
  it.each([
    ["19.0.0", "react.offscreen"],
    ["19.1.1", "react.activity"],
  ])("uses the Activity element type of React %s", (version, symbolName) => {
    expect(withReactPolyfills(createHostReact(version)).Activity).toBe(
      Symbol.for(symbolName),
    );
  });

  it("keeps the host's own useEffectEvent and Activity", () => {
    const react = { ...React };
    const polyfilledReact = withReactPolyfills(react);

    expect(polyfilledReact.useEffectEvent).toBe(React.useEffectEvent);
    expect(polyfilledReact.Activity).toBe(React.Activity);
  });

  it("returns a copy and leaves the host's React untouched", () => {
    const hostReact = Object.freeze(createHostReact("19.0.0"));
    const polyfilledReact = withReactPolyfills(hostReact);

    expect(polyfilledReact).not.toBe(hostReact);
    expect(polyfilledReact.useState).toBe(React.useState);
    expect(polyfilledReact.version).toBe("19.0.0");
    expect(hostReact).not.toHaveProperty("useEffectEvent");
    expect(hostReact).not.toHaveProperty("Activity");
  });
});

describe("useEffectEvent polyfill", () => {
  it("lets a child's layout effect read the latest props", () => {
    const readValues: string[] = [];

    const Child = ({ onCommit }: { onCommit: () => string }) => {
      React.useLayoutEffect(() => {
        readValues.push(onCommit());
      });
      return null;
    };

    const Parent = ({ value }: { value: string }) => {
      const readValue = useEffectEventPolyfill(() => value);
      return <Child onCommit={readValue} />;
    };

    const { rerender } = render(<Parent value="first" />);
    rerender(<Parent value="second" />);

    expect(readValues).toEqual(["first", "second"]);
  });

  it("keeps the same function across renders", () => {
    const events: Array<() => string> = [];

    const Component = ({ value }: { value: string }) => {
      events.push(useEffectEventPolyfill(() => value));
      return null;
    };

    const { rerender } = render(<Component value="first" />);
    rerender(<Component value="second" />);

    expect(events).toHaveLength(2);
    expect(events[0]).toBe(events[1]);
  });

  it("throws when called during the first render", () => {
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => undefined);

    const Component = () => {
      const readValue = useEffectEventPolyfill(() => "value");
      return <>{readValue()}</>;
    };

    expect(() => render(<Component />)).toThrow(
      "A function wrapped in useEffectEvent can't be called during rendering.",
    );
    consoleError.mockRestore();
  });
});
