import { type ReactNode, useEffect, useState } from "react";

import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";

import S from "./PrototypeSkeletonCrossfade.module.css";

// Keep in sync with the animation in PrototypeSkeletonCrossfade.module.css.
const FADE_OUT_MS = 300;

interface PrototypeSkeletonCrossfadeProps {
  isLoading: boolean;
  skeleton: ReactNode;
  children: ReactNode;
}

/**
 * PROTOTYPE: Roman's version. Shows `skeleton` while loading. When the content arrives, the
 * skeleton stays on top of it and fades out, instead of being swapped in a single frame.
 * Must be rendered inside a positioned element, such as a `Card`.
 */
export function PrototypeSkeletonCrossfade({
  isLoading,
  skeleton,
  children,
}: PrototypeSkeletonCrossfadeProps) {
  const [isRomansVersion] = useRomansVersion();
  const [wasLoading, setWasLoading] = useState(isLoading);
  const [isFadingOut, setIsFadingOut] = useState(false);

  if (wasLoading !== isLoading) {
    setWasLoading(isLoading);
    setIsFadingOut(!isLoading);
  }

  useEffect(() => {
    if (!isFadingOut) {
      return;
    }
    const timeoutId = setTimeout(() => setIsFadingOut(false), FADE_OUT_MS);
    return () => clearTimeout(timeoutId);
  }, [isFadingOut]);

  if (!isRomansVersion) {
    return isLoading ? skeleton : children;
  }

  return (
    <>
      {!isLoading && children}
      {(isLoading || isFadingOut) && (
        // The same element in both states, so the skeleton isn't remounted when the fade starts
        <div
          key="skeleton"
          className={isLoading ? S.inFlow : S.fadingOut}
          aria-hidden={!isLoading}
        >
          {skeleton}
        </div>
      )}
    </>
  );
}
