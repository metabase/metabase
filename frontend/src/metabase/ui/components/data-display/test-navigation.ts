import type { MouseEvent } from "react";

export interface TestDestination {
  href: string;
  onNavigate?: () => void;
}

export function getTestExpectationAnchor(expectationName: string) {
  return `expectation-${encodeURIComponent(expectationName.toWellFormed())}`;
}

export function getTestLinkProps({ href, onNavigate }: TestDestination) {
  return {
    href,
    onClick(event: MouseEvent<HTMLAnchorElement>) {
      if (
        !onNavigate ||
        event.defaultPrevented ||
        event.button !== 0 ||
        event.metaKey ||
        event.ctrlKey ||
        event.altKey ||
        event.shiftKey
      ) {
        return;
      }
      event.preventDefault();
      onNavigate();
    },
  };
}
