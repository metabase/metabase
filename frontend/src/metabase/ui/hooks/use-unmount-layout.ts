import { useLayoutEffect, useRef } from "react";

// identical to useUnmount from react-use but leverages useLayoutEffect
// instead of useEffect in the case you need access to the DOM elements
// you're about to unmount as part of your cleanup
export const useUnmountLayout = (fn: () => void): void => {
  const fnRef = useRef(fn);

  useLayoutEffect(() => {
    fnRef.current = fn;
  }, [fn]);

  useLayoutEffect(() => () => fnRef.current(), []);
};
