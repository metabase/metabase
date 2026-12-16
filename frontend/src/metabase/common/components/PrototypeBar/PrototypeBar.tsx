// PROTOTYPE: a debug bar for jumping between the ui-compose test pages. Its look is the picker from the
// prototype skill, so it's plain markup with fixed colors on purpose: it's chrome, not part of the app.
import { useEffect, useLayoutEffect, useRef, useState } from "react";

import { useLocation, useNavigate } from "metabase/router";
import { Switch } from "metabase/ui";

import S from "./PrototypeBar.module.css";
import { useRomansVersion } from "./use-romans-version";

const PAGES = [
  { label: "Monitor · Webhooks", path: "/monitor/webhooks" },
  {
    label: "Data Studio · Quality checks",
    path: "/data-studio/quality-checks",
  },
  { label: "Admin · Data retention", path: "/admin/settings/data-retention" },
  { label: "Main app · Bookmarks", path: "/bookmarks" },
];

export function PrototypeBar() {
  const { pathname } = useLocation();
  const navigate = useNavigate();
  const itemRefs = useRef<(HTMLButtonElement | null)[]>([]);
  const highlightRef = useRef<HTMLSpanElement>(null);
  const [isReady, setIsReady] = useState(false);
  const [isRomansVersion, setIsRomansVersion] = useRomansVersion();

  const activeIndex = PAGES.findIndex(
    ({ path }) => pathname === path || pathname.startsWith(`${path}/`),
  );

  useLayoutEffect(() => {
    const highlight = highlightRef.current;
    const item = itemRefs.current[activeIndex];
    if (!highlight) {
      return;
    }
    highlight.style.opacity = item ? "1" : "0";
    if (item) {
      highlight.style.width = `${item.offsetWidth}px`;
      highlight.style.transform = `translateX(${item.offsetLeft}px)`;
    }
  }, [activeIndex]);

  useEffect(() => {
    // turn the slide on only after first paint, so the load doesn't animate
    const frame = requestAnimationFrame(() => setIsReady(true));
    return () => cancelAnimationFrame(frame);
  }, []);

  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      const { target } = event;
      const isTyping =
        target instanceof HTMLElement &&
        (/^(INPUT|TEXTAREA|SELECT)$/.test(target.tagName) ||
          target.isContentEditable);
      if (isTyping || event.metaKey || event.ctrlKey || event.altKey) {
        return;
      }
      const page = PAGES[parseInt(event.key, 10) - 1];
      if (page) {
        navigate(page.path);
      }
    };
    document.addEventListener("keydown", handleKeyDown);
    return () => document.removeEventListener("keydown", handleKeyDown);
  }, [navigate]);

  return (
    <nav
      className={S.picker}
      aria-label="Prototype pages"
      data-ready={isReady ? "" : undefined}
    >
      <span ref={highlightRef} className={S.highlight} aria-hidden="true" />
      {PAGES.map((page, index) => (
        <button
          key={page.path}
          ref={(element) => {
            itemRefs.current[index] = element;
          }}
          type="button"
          className={S.item}
          data-active={index === activeIndex ? "" : undefined}
          aria-current={index === activeIndex ? "page" : undefined}
          onClick={() => navigate(page.path)}
        >
          {page.label}
        </button>
      ))}
      <span className={S.divider} aria-hidden="true" />
      <Switch
        classNames={{
          root: S.switch,
          body: S.switchBody,
          track: S.switchTrack,
          label: S.switchLabel,
        }}
        label="Roman's version"
        checked={isRomansVersion}
        onChange={(event) => setIsRomansVersion(event.currentTarget.checked)}
      />
    </nav>
  );
}
