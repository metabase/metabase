import { useLayoutEffect, useRef } from "react";

export const useCurrentRef = function <T>(value: T) {
  const ref = useRef(value);
  useLayoutEffect(() => {
    ref.current = value;
  }, [value]);

  return ref;
};
