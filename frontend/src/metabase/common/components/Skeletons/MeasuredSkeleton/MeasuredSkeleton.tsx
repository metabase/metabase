import cx from "classnames";
import { type ReactNode, useLayoutEffect, useRef, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import visuallyHidden from "metabase/css/core/visually-hidden.module.css";
import { Skeleton } from "metabase/ui";

import S from "./MeasuredSkeleton.module.css";
import { type Bone, measureBones } from "./utils";

const COVERED_ATTRIBUTE = "data-skeleton-covered";

type MeasuredSkeletonProps = {
  /**
   * The content as it will look once loaded, rendered from sample data. It's
   * laid out but never shown or reachable, so it must render without fetching
   * or other side effects.
   */
  children: ReactNode;
  /** For the element that wraps the sample, when it has to fit a layout. */
  className?: string;
};

/**
 * A skeleton measured from the content it stands in for: a bar over each line
 * of text in `children` and a block over each image, control, and element with
 * a surface of its own, such as a button. Backgrounds and borders of anything
 * larger are kept, so cards and tables keep their frames. `SKELETON_HINTS`
 * adjust how an element is drawn.
 *
 * It takes exactly the room the sample does, so content rendered the same way
 * from real data replaces it without moving anything. Pair it with
 * `SkeletonSwap` to crossfade into that content.
 */
export function MeasuredSkeleton({
  children,
  className,
}: MeasuredSkeletonProps) {
  const rootRef = useRef<HTMLDivElement>(null);
  const sampleRef = useRef<HTMLDivElement>(null);
  const layerRef = useRef<HTMLDivElement>(null);
  const [bones, setBones] = useState<Bone[]>([]);

  useLayoutEffect(() => {
    const root = rootRef.current;
    const sample = sampleRef.current;
    const layer = layerRef.current;
    if (!root || !sample || !layer) {
      return;
    }

    let covered = new Set<Element>();
    let frame = 0;

    const measure = () => {
      const measurement = measureBones(sample, layer);

      for (const element of covered) {
        if (!measurement.covered.has(element)) {
          element.removeAttribute(COVERED_ATTRIBUTE);
        }
      }
      for (const element of measurement.covered) {
        element.setAttribute(COVERED_ATTRIBUTE, "");
      }
      covered = measurement.covered;

      setBones((previous) =>
        _.isEqual(previous, measurement.bones) ? previous : measurement.bones,
      );
    };
    const scheduleMeasure = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(measure);
    };

    // Measured before the first paint, so the sample never shows without bones
    measure();

    const resizeObserver = new ResizeObserver(scheduleMeasure);
    resizeObserver.observe(root);
    const mutationObserver = new MutationObserver(scheduleMeasure);
    mutationObserver.observe(sample, {
      childList: true,
      subtree: true,
      characterData: true,
    });
    window.addEventListener("resize", scheduleMeasure);
    // Images in the sample, which take their size once loaded
    sample.addEventListener("load", scheduleMeasure, true);
    // Text is measured again once web fonts have swapped in. jsdom has none.
    let isMounted = true;
    if ("fonts" in document) {
      void document.fonts.ready.then(() => {
        if (isMounted) {
          scheduleMeasure();
        }
      });
    }

    return () => {
      isMounted = false;
      cancelAnimationFrame(frame);
      resizeObserver.disconnect();
      mutationObserver.disconnect();
      window.removeEventListener("resize", scheduleMeasure);
      sample.removeEventListener("load", scheduleMeasure, true);
    };
  }, []);

  return (
    <div
      ref={rootRef}
      className={cx(S.root, className)}
      aria-busy
      data-testid="loading-indicator"
    >
      <span role="status" className={visuallyHidden.visuallyHidden}>
        {t`Loading...`}
      </span>
      <div ref={sampleRef} className={S.sample} aria-hidden inert>
        {children}
      </div>
      <div ref={layerRef} className={S.bones} aria-hidden>
        {bones.map((bone, index) => (
          <Skeleton
            key={index}
            className={S.bone}
            radius={bone.radius}
            style={{
              left: bone.left,
              top: bone.top,
              width: bone.width,
              height: bone.height,
            }}
            data-testid="skeleton-bone"
          />
        ))}
      </div>
    </div>
  );
}
