import { type MouseEvent, type ReactNode, useState } from "react";

// Before the real URL is computed, a non-empty href keeps the link focusable,
// so focusing it can trigger that computation.
const HREF_PLACEHOLDER = "#";

type ClickBehaviorLinkProps = {
  children: ReactNode;
  /** Returns `undefined` when clicking the cell does not open a URL. */
  getHref: () => string | undefined;
};

/**
 * Makes the content of a table cell a native link to its click behavior target,
 * so the browser can open it in a new tab. A plain click is left to the cell,
 * which navigates in-app.
 */
export const ClickBehaviorLink = ({
  children,
  getHref,
}: ClickBehaviorLinkProps) => {
  // Building the URL is expensive, so it waits until the link is hovered or
  // focused.
  const [href, setHref] = useState<string | undefined>(HREF_PLACEHOLDER);
  const updateHref = () => setHref(getHref());

  const handleMouseDown = (event: MouseEvent) => {
    // The href set on hover may not have rendered yet, so compute it again.
    const currentHref = getHref();
    setHref(currentHref);

    // Opening a new tab must not also change the grid's cell selection.
    if (currentHref !== undefined && opensInNewTab(event)) {
      event.stopPropagation();
    }
  };

  const handleClick = (event: MouseEvent) => {
    if (!opensInNewTab(event)) {
      event.preventDefault();
    }
  };

  return (
    <a
      href={href}
      // Dragging across cells selects them.
      draggable={false}
      onMouseEnter={updateHref}
      onFocus={updateHref}
      onTouchStart={updateHref}
      onMouseDown={handleMouseDown}
      onClick={handleClick}
    >
      {children}
    </a>
  );
};

function opensInNewTab(event: MouseEvent) {
  return event.button === 1 || event.metaKey || event.ctrlKey;
}
