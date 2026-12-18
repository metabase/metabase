import cx from "classnames";
import {
  type ReactNode,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import { isReducedMotionPreferred } from "metabase/utils/dom";

import S from "./SkeletonSwap.module.css";

/** How long the content has to go without changing to count as drawn. */
const SETTLE_QUIET_MS = 80;

/** The longest the skeleton waits on content that keeps changing. */
const SETTLE_MAX_MS = 2000;

/** Matches the crossfade in SkeletonSwap.module.css. */
const FADE_MS = 200;

/**
 * - `skeleton`: loading; only the skeleton is mounted.
 * - `settling`: loaded; the content is mounted, unseen and inert, under the
 *   skeleton while it draws.
 * - `fading`: the content has drawn; the skeleton fades out over it.
 * - `shown`: only the content is mounted.
 */
type Phase = "skeleton" | "settling" | "fading" | "shown";

type SkeletonSwapProps = {
  loading: boolean;
  /**
   * Shown while loading. It should mark itself as a loading region, as
   * `LoadingSkeleton` and `MeasuredSkeleton` do.
   */
  skeleton: ReactNode;
  /**
   * Mounted once loaded. The JSX is still evaluated while loading, so it must
   * not read data that isn't there yet.
   */
  children: ReactNode;
  /** For the element that wraps both, when it has to fit a layout. */
  className?: string;
};

/**
 * Replaces a skeleton with its content without anything popping in. Once
 * loaded, the content is laid out and drawn unseen under the skeleton, since
 * tables and charts take a moment to measure themselves and draw, and only
 * once it stops changing does the skeleton crossfade into it.
 *
 * The swap is immediate when the content is loaded from the start, when
 * nothing is rendered (a hidden subtree, or an environment without layout), and
 * the fade is skipped for people who prefer reduced motion.
 */
export function SkeletonSwap({
  loading,
  skeleton,
  children,
  className,
}: SkeletonSwapProps) {
  const rootRef = useRef<HTMLDivElement>(null);
  const contentRef = useRef<HTMLDivElement>(null);
  const [phase, setPhase] = useState<Phase>(loading ? "skeleton" : "shown");

  // Follows `loading` during render, so neither layer shows in the wrong phase
  // for a frame
  if (loading && phase !== "skeleton") {
    setPhase("skeleton");
  } else if (!loading && phase === "skeleton") {
    setPhase("settling");
  }

  useLayoutEffect(() => {
    const root = rootRef.current;
    const content = contentRef.current;
    if (phase !== "settling" || !root || !content) {
      return;
    }

    const isRendered = root.getClientRects().length > 0;
    if (!isRendered) {
      setPhase("shown");
      return;
    }

    const revealedPhase = isReducedMotionPreferred() ? "shown" : "fading";
    const start = performance.now();
    let quietTimer: ReturnType<typeof setTimeout> | undefined;

    const waitForQuiet = () => {
      clearTimeout(quietTimer);
      quietTimer = setTimeout(() => {
        const hasTimedOut = performance.now() - start > SETTLE_MAX_MS;
        // Content still loading parts of its own shows them as busy regions
        // (skeletons). A small spinner, like a table's sync status, isn't one.
        const isStillLoading =
          content.querySelector('[aria-busy="true"]') != null;

        if (isStillLoading && !hasTimedOut) {
          waitForQuiet();
        } else {
          setPhase(revealedPhase);
        }
      }, SETTLE_QUIET_MS);
    };

    const observer = new MutationObserver(() => {
      if (performance.now() - start < SETTLE_MAX_MS) {
        waitForQuiet();
      }
    });
    // Attributes other than these change throughout a chart's entrance
    // animation, which is fine to reveal mid-way
    observer.observe(content, {
      childList: true,
      subtree: true,
      characterData: true,
      attributes: true,
      attributeFilter: ["class", "style"],
    });
    waitForQuiet();

    return () => {
      observer.disconnect();
      clearTimeout(quietTimer);
    };
  }, [phase]);

  useEffect(() => {
    if (phase !== "fading") {
      return;
    }
    const timer = setTimeout(() => setPhase("shown"), FADE_MS);
    return () => clearTimeout(timer);
  }, [phase]);

  const isContentMounted = phase !== "skeleton";
  const isSkeletonMounted = phase !== "shown";
  const isSettling = phase === "settling";
  const isFading = phase === "fading";

  return (
    <div
      ref={rootRef}
      className={cx(S.root, className)}
      aria-busy={isSkeletonMounted}
    >
      {isContentMounted && (
        <div
          ref={contentRef}
          className={cx(S.layer, {
            [S.unseen]: isSettling,
            [S.fadingIn]: isFading,
          })}
          aria-hidden={isSettling}
          inert={isSettling}
        >
          {children}
        </div>
      )}
      {isSkeletonMounted && (
        <div
          className={cx(S.layer, {
            [S.overlay]: isContentMounted,
            [S.fadingOut]: isFading,
          })}
          aria-hidden={isFading}
          inert={isFading}
        >
          {skeleton}
        </div>
      )}
    </div>
  );
}
