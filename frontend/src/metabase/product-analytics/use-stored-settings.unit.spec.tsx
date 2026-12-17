import { act } from "@testing-library/react";

import { renderHookWithProviders } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import { encodeSettings } from "./url-state";
import { useStoredSettings } from "./use-stored-settings";

type TestSettings = {
  granularity: string;
  counting: string;
  drill: string | null;
  "display.settings": Record<string, unknown>;
  "display.colors": Record<string, string>;
};

const PATH = "/product-analysis/new";
const SEARCH = "?kind=habit&table=1";

type SetupOpts = {
  hash?: string;
  savedSettings?: Record<string, unknown>;
};

const setup = ({ hash = "", savedSettings }: SetupOpts = {}) => {
  const { result, router } = renderHookWithProviders(
    () => useStoredSettings<TestSettings>(savedSettings),
    { withRouter: true, initialRoute: `${PATH}${SEARCH}${hash}` },
  );
  const testRouter = checkNotNull(router);
  const getHash = () => testRouter.location.hash.replace(/^#/, "");
  return { result, router: testRouter, getHash };
};

const SAVED = { granularity: "week", counting: "person" };

describe("useStoredSettings", () => {
  it("has no stored settings without a hash", () => {
    const { result } = setup();

    expect(result.current.storedSettings).toEqual({});
  });

  it("reads the stored settings from the hash", () => {
    const stored = { granularity: "week" };
    const { result } = setup({ hash: `#${encodeSettings(stored)}` });

    expect(result.current.storedSettings).toEqual(stored);
  });

  it("ignores a broken hash", () => {
    const { result } = setup({ hash: "#not-settings" });

    expect(result.current.storedSettings).toEqual({});
  });

  it("writes each change to the hash, keeping the path and query string", () => {
    const { result, router, getHash } = setup();

    act(() => result.current.onChangeSettings({ granularity: "week" }));
    act(() => result.current.onChangeSettings({ counting: "session" }));

    const stored = { granularity: "week", counting: "session" };
    expect(result.current.storedSettings).toEqual(stored);
    expect(getHash()).toBe(encodeSettings(stored));
    expect(router.location.pathname).toBe(PATH);
    expect(router.location.search).toBe(SEARCH);
  });

  it("steps through changes with browser back and forward", () => {
    const { result, router, getHash } = setup();

    act(() => result.current.onChangeSettings({ granularity: "week" }));
    act(() => result.current.onChangeSettings({ granularity: "month" }));

    act(() => router.back());
    expect(result.current.storedSettings).toEqual({ granularity: "week" });

    act(() => router.back());
    expect(result.current.storedSettings).toEqual({});
    expect(getHash()).toBe("");

    act(() => router.forward());
    expect(result.current.storedSettings).toEqual({ granularity: "week" });

    act(() => router.forward());
    expect(result.current.storedSettings).toEqual({ granularity: "month" });
    expect(getHash()).toBe(encodeSettings({ granularity: "month" }));
  });

  it("doesn't add a history entry for a change that changes nothing", () => {
    const { result, router } = setup();

    act(() => result.current.onChangeSettings({ granularity: "week" }));
    act(() => result.current.onChangeSettings({ granularity: "week" }));

    act(() => router.back());
    expect(result.current.storedSettings).toEqual({});
  });

  describe("with saved settings", () => {
    it("starts from the saved settings, with no unsaved changes", () => {
      const { result, getHash } = setup({ savedSettings: SAVED });

      expect(result.current.storedSettings).toEqual(SAVED);
      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(result.current.hasUnsavedQueryChanges).toBe(false);
      expect(getHash()).toBe("");
    });

    it("keeps a change in the hash, on top of the saved settings", () => {
      const { result, getHash } = setup({ savedSettings: SAVED });

      act(() => result.current.onChangeSettings({ granularity: "month" }));

      const stored = { ...SAVED, granularity: "month" };
      expect(result.current.storedSettings).toEqual(stored);
      expect(result.current.hasUnsavedChanges).toBe(true);
      expect(result.current.hasUnsavedQueryChanges).toBe(true);
      expect(getHash()).toBe(encodeSettings(stored));
    });

    it.each([
      ["chart settings", { "display.settings": { "graph.show_values": true } }],
      ["colors", { "display.colors": { series: "#EF8C8C" } }],
    ] as const)(
      "counts a change to the display's %s as unsaved, but not as a query change",
      (_description, change) => {
        const { result, getHash } = setup({ savedSettings: SAVED });

        act(() => result.current.onChangeSettings(change));

        const stored = { ...SAVED, ...change };
        expect(result.current.storedSettings).toEqual(stored);
        expect(result.current.hasUnsavedChanges).toBe(true);
        expect(result.current.hasUnsavedQueryChanges).toBe(false);
        expect(getHash()).toBe(encodeSettings(stored));
      },
    );

    it("counts a query change made alongside a display change", () => {
      const { result } = setup({ savedSettings: SAVED });

      act(() =>
        result.current.onChangeSettings({
          "display.colors": { series: "#EF8C8C" },
        }),
      );
      act(() => result.current.onChangeSettings({ granularity: "month" }));

      expect(result.current.hasUnsavedChanges).toBe(true);
      expect(result.current.hasUnsavedQueryChanges).toBe(true);
    });

    it("clears the hash when a change goes back to the saved settings", () => {
      const { result, getHash } = setup({ savedSettings: SAVED });

      act(() => result.current.onChangeSettings({ granularity: "month" }));
      act(() => result.current.onChangeSettings({ granularity: "week" }));

      expect(result.current.storedSettings).toEqual(SAVED);
      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(getHash()).toBe("");
    });

    it("keeps a drill in the hash, without it being an unsaved change", () => {
      const { result, getHash } = setup({ savedSettings: SAVED });

      act(() => result.current.onChangeSettings({ drill: "a cell" }));

      const stored = { ...SAVED, drill: "a cell" };
      expect(result.current.storedSettings).toEqual(stored);
      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(getHash()).toBe(encodeSettings(stored));
    });

    it("clears the hash when the drill is cleared and the rest is saved", () => {
      const { result, getHash } = setup({ savedSettings: SAVED });

      act(() => result.current.onChangeSettings({ drill: "a cell" }));
      act(() => result.current.onChangeSettings({ drill: null }));

      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(getHash()).toBe("");
    });

    it("counts a change made alongside a drill", () => {
      const { result } = setup({ savedSettings: SAVED });

      act(() => result.current.onChangeSettings({ drill: "a cell" }));
      act(() => result.current.onChangeSettings({ granularity: "month" }));

      expect(result.current.hasUnsavedChanges).toBe(true);
    });

    it("discards the unsaved changes, and browser back brings them back", () => {
      const { result, router, getHash } = setup({ savedSettings: SAVED });
      act(() => result.current.onChangeSettings({ granularity: "day" }));
      expect(result.current.hasUnsavedChanges).toBe(true);

      act(() => result.current.onDiscardChanges());

      expect(getHash()).toBe("");
      expect(result.current.storedSettings).toEqual(SAVED);
      expect(result.current.hasUnsavedChanges).toBe(false);

      act(() => router.back());
      expect(result.current.storedSettings).toEqual({
        ...SAVED,
        granularity: "day",
      });
      expect(result.current.hasUnsavedChanges).toBe(true);
    });

    it("adds no history entry when there's nothing to discard", () => {
      const { result, router } = setup({ savedSettings: SAVED });
      const navigate = jest.spyOn(router, "navigate");

      act(() => result.current.onDiscardChanges());

      expect(navigate).not.toHaveBeenCalled();
    });

    it("drops a hash that holds the saved settings", () => {
      const { result, getHash } = setup({
        savedSettings: SAVED,
        hash: `#${encodeSettings(SAVED)}`,
      });

      expect(result.current.storedSettings).toEqual(SAVED);
      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(getHash()).toBe("");
    });
  });
});
