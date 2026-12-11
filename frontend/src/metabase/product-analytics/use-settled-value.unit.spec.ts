import { renderHook } from "@testing-library/react";

import { useSettledValue } from "./use-settled-value";

type Props = { value: string | null; isPending: boolean };

const setup = (initialProps: Props) =>
  renderHook(
    ({ value, isPending }: Props) => useSettledValue(value, isPending),
    {
      initialProps,
    },
  );

describe("useSettledValue", () => {
  it("gives the value while it isn't pending", () => {
    const { result, rerender } = setup({ value: "first", isPending: false });
    expect(result.current).toBe("first");

    rerender({ value: "second", isPending: false });
    expect(result.current).toBe("second");
  });

  it("keeps the value from before it was pending", () => {
    const { result, rerender } = setup({ value: "first", isPending: false });

    rerender({ value: null, isPending: true });
    expect(result.current).toBe("first");

    rerender({ value: "second", isPending: false });
    expect(result.current).toBe("second");
  });

  it("has nothing to keep when it starts out pending", () => {
    const { result } = setup({ value: null, isPending: true });

    expect(result.current).toBeNull();
  });

  it("doesn't bring back a value from before the last settled one", () => {
    const { result, rerender } = setup({ value: "first", isPending: false });

    rerender({ value: null, isPending: true });
    rerender({ value: null, isPending: false });
    rerender({ value: null, isPending: true });

    expect(result.current).toBeNull();
  });
});
