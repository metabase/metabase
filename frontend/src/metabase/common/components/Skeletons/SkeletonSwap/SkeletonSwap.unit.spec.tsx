import { type ReactNode, useEffect, useState } from "react";

import { act, render, screen } from "__support__/ui";

import { SkeletonSwap } from "./SkeletonSwap";

const SKELETON = <div data-testid="loading-indicator">Skeleton</div>;

const INERT_SELECTOR = "[inert] *";
const BUSY_SELECTOR = "[aria-busy='true'] *";

/** Short enough that React renders as time passes, as it does in a browser. */
const TIME_STEP_MS = 20;

/** Less than the content has to stay unchanged for before it's revealed. */
const BEFORE_SETTLED_MS = 60;
/** Enough for content that doesn't change to be revealed. */
const SETTLED_MS = 100;
/** Enough for the skeleton to have faded out once the content is revealed. */
const FADED_MS = 300;
/** Less than the longest the skeleton waits for its content. */
const BEFORE_GIVING_UP_MS = 1500;
/** Enough for the skeleton to give up waiting and fade out. */
const GIVEN_UP_MS = 2600;

interface SetupOpts {
  loading: boolean;
  content?: ReactNode;
}

const getSwap = ({
  loading,
  content = <button>Refresh</button>,
}: SetupOpts) => (
  <SkeletonSwap loading={loading} skeleton={SKELETON}>
    {content}
  </SkeletonSwap>
);

const setup = (opts: SetupOpts) => {
  const { rerender } = render(getSwap(opts));

  return { update: (nextOpts: SetupOpts) => rerender(getSwap(nextOpts)) };
};

const advanceTime = async (ms: number) => {
  for (let elapsed = 0; elapsed < ms; elapsed += TIME_STEP_MS) {
    await act(() => jest.advanceTimersByTimeAsync(TIME_STEP_MS));
  }
};

const queryShownSkeleton = () =>
  screen
    .queryAllByText("Skeleton")
    .find((skeleton) => !skeleton.matches(INERT_SELECTOR));

const queryShownContent = () =>
  screen.queryByRole("button", { name: "Refresh" });

const queryUnseenContent = () =>
  screen.queryByText("Refresh", { selector: INERT_SELECTOR });

/** Makes elements count as laid out, as they are in a browser. */
const mockLayout = () => {
  const rect = new DOMRect(0, 0, 100, 100);
  jest
    .spyOn(Element.prototype, "getClientRects")
    .mockReturnValue(Object.assign([rect], { item: () => rect }));
};

const mockReducedMotion = () => {
  jest.spyOn(window, "matchMedia").mockImplementation((query) => ({
    matches: query.includes("prefers-reduced-motion: reduce"),
    media: query,
    onchange: null,
    addListener: () => undefined,
    removeListener: () => undefined,
    addEventListener: () => undefined,
    removeEventListener: () => undefined,
    dispatchEvent: () => true,
  }));
};

type MountProbeProps = {
  onMount: () => void;
};

function MountProbe({ onMount }: MountProbeProps) {
  useEffect(() => {
    onMount();
  }, [onMount]);

  return <button>Refresh</button>;
}

const TICK_MS = 50;

/** Content that never stops changing. */
function Ticker() {
  const [ticks, setTicks] = useState(0);

  useEffect(() => {
    const interval = setInterval(() => setTicks((count) => count + 1), TICK_MS);
    return () => clearInterval(interval);
  }, []);

  return (
    <>
      <button>Refresh</button>
      <p>{`Ticks: ${ticks}`}</p>
    </>
  );
}

describe("SkeletonSwap", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("without layout", () => {
    it("shows the skeleton, and not the content, while loading", () => {
      setup({ loading: true });

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();
    });

    it("marks the region busy only while the skeleton is there", () => {
      const { update } = setup({ loading: true });

      expect(
        screen.getByText("Skeleton", { selector: BUSY_SELECTOR }),
      ).toBeInTheDocument();

      update({ loading: false });

      expect(
        screen.queryByText("Refresh", { selector: BUSY_SELECTOR }),
      ).not.toBeInTheDocument();
    });

    it("shows content that's loaded from the start at once", () => {
      setup({ loading: false });

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("swaps the skeleton for the content as soon as it's loaded", () => {
      const { update } = setup({ loading: true });

      update({ loading: false });

      expect(queryShownContent()).toBeInTheDocument();
      expect(queryUnseenContent()).not.toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("shows the skeleton again when loading again", () => {
      const { update } = setup({ loading: false });

      update({ loading: true });

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();
    });
  });

  describe("with layout", () => {
    beforeEach(() => {
      jest.useFakeTimers();
      mockLayout();
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    it("shows content that's loaded from the start at once", () => {
      setup({ loading: false });

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("mounts the content out of reach, under the skeleton, once loaded", () => {
      const { update } = setup({ loading: true });

      update({ loading: false });

      expect(queryUnseenContent()).toBeInTheDocument();
      expect(queryShownContent()).not.toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();
    });

    it("reveals the content once it has stopped changing, then removes the skeleton", async () => {
      const { update } = setup({ loading: true });
      update({ loading: false });

      await advanceTime(BEFORE_SETTLED_MS);

      expect(queryShownContent()).not.toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();

      await advanceTime(SETTLED_MS - BEFORE_SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(queryUnseenContent()).not.toBeInTheDocument();
      expect(queryShownSkeleton()).toBeUndefined();
      expect(
        screen.getByText("Skeleton", { selector: INERT_SELECTOR }),
      ).toBeInTheDocument();

      await advanceTime(FADED_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("mounts the content only once", async () => {
      const onMount = jest.fn<void, []>();
      const content = <MountProbe onMount={onMount} />;
      const { update } = setup({ loading: true, content });

      update({ loading: false, content });
      await advanceTime(SETTLED_MS + FADED_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(onMount).toHaveBeenCalledTimes(1);
    });

    it("waits longer when the content changes", async () => {
      const { update } = setup({ loading: true });
      update({ loading: false });
      await advanceTime(BEFORE_SETTLED_MS);

      update({
        loading: false,
        content: (
          <>
            <button>Refresh</button>
            <p>A row that arrived late</p>
          </>
        ),
      });
      await advanceTime(BEFORE_SETTLED_MS);

      expect(queryShownContent()).not.toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();

      await advanceTime(SETTLED_MS - BEFORE_SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
    });

    it("waits longer when the content is restyled", async () => {
      const { update } = setup({
        loading: true,
        content: <button style={{ width: 10 }}>Refresh</button>,
      });
      update({
        loading: false,
        content: <button style={{ width: 10 }}>Refresh</button>,
      });
      await advanceTime(BEFORE_SETTLED_MS);

      update({
        loading: false,
        content: <button style={{ width: 200 }}>Refresh</button>,
      });
      await advanceTime(BEFORE_SETTLED_MS);

      expect(queryShownContent()).not.toBeInTheDocument();

      await advanceTime(SETTLED_MS - BEFORE_SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
    });

    it("doesn't wait for attributes that an entrance animation changes", async () => {
      const { update } = setup({ loading: true });
      update({
        loading: false,
        content: <button data-progress="0.1">Refresh</button>,
      });
      await advanceTime(BEFORE_SETTLED_MS);

      update({
        loading: false,
        content: <button data-progress="0.9">Refresh</button>,
      });
      await advanceTime(SETTLED_MS - BEFORE_SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
    });

    it("waits while the content shows a skeleton of its own", async () => {
      const { update } = setup({ loading: true });
      update({
        loading: false,
        content: <div aria-busy="true">Loading chart</div>,
      });

      await advanceTime(BEFORE_GIVING_UP_MS);

      expect(
        screen.getByText("Loading chart", { selector: INERT_SELECTOR }),
      ).toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();

      update({ loading: false });
      await advanceTime(SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
    });

    it("doesn't wait for a spinner in the content", async () => {
      const { update } = setup({ loading: true });
      update({
        loading: false,
        content: <div data-testid="loading-indicator">Syncing</div>,
      });

      await advanceTime(SETTLED_MS);

      expect(screen.getByText("Syncing")).toBeInTheDocument();
      expect(
        screen.queryByText("Syncing", { selector: INERT_SELECTOR }),
      ).not.toBeInTheDocument();
    });

    it("stops waiting for a loader of the content's that never goes away", async () => {
      const { update } = setup({ loading: true });
      update({
        loading: false,
        content: <div aria-busy="true">Loading chart</div>,
      });

      await advanceTime(GIVEN_UP_MS);

      expect(screen.getByText("Loading chart")).toBeInTheDocument();
      expect(
        screen.queryByText("Loading chart", { selector: INERT_SELECTOR }),
      ).not.toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("stops waiting for content that never stops changing", async () => {
      const { update } = setup({ loading: true, content: <Ticker /> });
      update({ loading: false, content: <Ticker /> });

      await advanceTime(BEFORE_GIVING_UP_MS);

      expect(queryShownContent()).not.toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();

      await advanceTime(GIVEN_UP_MS - BEFORE_GIVING_UP_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("removes the skeleton without a fade for people who prefer reduced motion", async () => {
      mockReducedMotion();
      const { update } = setup({ loading: true });
      update({ loading: false });

      await advanceTime(SETTLED_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });

    it("goes back to the skeleton when loading again before the content is revealed", async () => {
      const { update } = setup({ loading: true });
      update({ loading: false });
      await advanceTime(BEFORE_SETTLED_MS);

      update({ loading: true });

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();

      await advanceTime(SETTLED_MS + FADED_MS);

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();
    });

    it("goes back to the skeleton when loading again during the fade", async () => {
      const { update } = setup({ loading: true });
      update({ loading: false });
      await advanceTime(SETTLED_MS);

      update({ loading: true });

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();

      await advanceTime(FADED_MS);

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();
    });

    it("goes back to the skeleton when loading again, then swaps again", async () => {
      const { update } = setup({ loading: true });
      update({ loading: false });
      await advanceTime(SETTLED_MS + FADED_MS);

      update({ loading: true });

      expect(queryShownSkeleton()).toBeInTheDocument();
      expect(screen.queryByText("Refresh")).not.toBeInTheDocument();

      update({ loading: false });

      expect(queryUnseenContent()).toBeInTheDocument();
      expect(queryShownSkeleton()).toBeInTheDocument();

      await advanceTime(SETTLED_MS + FADED_MS);

      expect(queryShownContent()).toBeInTheDocument();
      expect(screen.queryByText("Skeleton")).not.toBeInTheDocument();
    });
  });
});
