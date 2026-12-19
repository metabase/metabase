// PROTOTYPE: variant picker harness. Chrome, not part of the design. Delete
// it together with the variants that lose once a winner is promoted.
import {
  Fragment,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import { Icon, Menu } from "metabase/ui";

import "./PrototypePicker.module.css";

function getRequestedVariant(param: string, count: number) {
  const requested = parseInt(
    new URLSearchParams(window.location.search).get(param) ?? "",
    10,
  );
  return requested >= 1 && requested <= count ? requested - 1 : 0;
}

/**
 * Which variant is showing on one axis, kept in the query string as
 * `?param=N`. `mountKey` changes on every switch, so the variant re-mounts.
 */
export function usePrototypeVariant(count: number, param = "v") {
  const [current, setCurrent] = useState(() =>
    getRequestedVariant(param, count),
  );
  const [mountKey, setMountKey] = useState(0);

  const select = useCallback(
    (index: number) => {
      if (index < 0 || index >= count) {
        return;
      }
      setCurrent(index);
      setMountKey((key) => key + 1);
      const url = new URL(window.location.href);
      url.searchParams.set(param, String(index + 1));
      // Keep the router's history state, so back/forward still work.
      window.history.replaceState(window.history.state, "", url);
    },
    [count, param],
  );

  return { current, mountKey, select };
}

/** One axis of the exploration: a set of variants, one of them showing. */
export interface PickerGroup {
  names: string[];
  current: number;
  onSelect: (index: number) => void;
  /**
   * A letter that steps through the group. The first group needs none: the
   * number and arrow keys are its own.
   */
  cycleKey?: string;
  /**
   * The variants from this index on are kept for the record. They share one
   * button, which opens a menu of them.
   */
  menuFrom?: number;
  /** What that button says while none of its variants is showing. */
  menuLabel?: string;
}

interface PrototypePickerProps {
  groups: PickerGroup[];
}

export function PrototypePicker({ groups }: PrototypePickerProps) {
  const pickerRef = useRef<HTMLElement>(null);

  // Enable the slide only after first paint, so load doesn't animate.
  useEffect(() => {
    let inner = 0;
    const outer = requestAnimationFrame(() => {
      inner = requestAnimationFrame(() =>
        pickerRef.current?.setAttribute("data-ready", ""),
      );
    });
    return () => {
      cancelAnimationFrame(outer);
      cancelAnimationFrame(inner);
    };
  }, []);

  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      const target = event.target;
      if (
        target instanceof HTMLElement &&
        (/^(INPUT|TEXTAREA|SELECT)$/.test(target.tagName) ||
          target.isContentEditable)
      ) {
        return;
      }
      if (event.metaKey || event.ctrlKey || event.altKey) {
        return;
      }

      const [first] = groups;
      const count = first.names.length;
      const number = parseInt(event.key, 10);
      if (number >= 1 && number <= count) {
        first.onSelect(number - 1);
      } else if (event.key === "ArrowRight") {
        first.onSelect((first.current + 1) % count);
      } else if (event.key === "ArrowLeft") {
        first.onSelect((first.current - 1 + count) % count);
      } else {
        const group = groups.find(
          (group) => group.cycleKey === event.key.toLowerCase(),
        );
        group?.onSelect((group.current + 1) % group.names.length);
      }
    };
    document.addEventListener("keydown", handleKeyDown);
    return () => document.removeEventListener("keydown", handleKeyDown);
  }, [groups]);

  return (
    <nav
      className="proto-picker"
      aria-label="Prototype variants"
      ref={pickerRef}
    >
      {groups.map((group, index) => (
        <Fragment key={group.names.join()}>
          {index > 0 && (
            <span className="proto-picker-divider" aria-hidden="true" />
          )}
          <PickerItems group={group} />
        </Fragment>
      ))}
    </nav>
  );
}

function PickerItems({ group }: { group: PickerGroup }) {
  const { names, current, onSelect, menuLabel } = group;
  const menuFrom = group.menuFrom ?? names.length;
  const isMenuVariantShowing = current >= menuFrom;
  // The button of the menu stands for every variant inside it.
  const highlightIndex = Math.min(current, menuFrom);
  const highlightRef = useRef<HTMLSpanElement>(null);
  const itemRefs = useRef<(HTMLButtonElement | null)[]>([]);

  const moveHighlight = useCallback(() => {
    const item = itemRefs.current[highlightIndex];
    const highlight = highlightRef.current;
    if (item && highlight) {
      highlight.style.width = `${item.offsetWidth}px`;
      highlight.style.transform = `translateX(${item.offsetLeft}px)`;
    }
    // The menu's button is as wide as the name it shows, hence `current`.
  }, [highlightIndex, current]);

  useLayoutEffect(() => {
    moveHighlight();
    window.addEventListener("resize", moveHighlight);
    return () => window.removeEventListener("resize", moveHighlight);
  }, [moveHighlight]);

  return (
    <>
      <span
        className="proto-picker-highlight"
        aria-hidden="true"
        ref={highlightRef}
      />
      {names.slice(0, menuFrom).map((name, index) => (
        <button
          key={name}
          className="proto-picker-item"
          data-active={index === current ? "" : undefined}
          aria-current={index === current ? "true" : undefined}
          ref={(element) => {
            itemRefs.current[index] = element;
          }}
          onClick={() => onSelect(index)}
        >
          {name}
        </button>
      ))}
      {menuFrom < names.length && (
        <Menu position="top">
          <Menu.Target>
            <button
              className="proto-picker-item"
              data-active={isMenuVariantShowing ? "" : undefined}
              aria-current={isMenuVariantShowing ? "true" : undefined}
              ref={(element) => {
                itemRefs.current[menuFrom] = element;
              }}
            >
              {isMenuVariantShowing ? names[current] : menuLabel} ▾
            </button>
          </Menu.Target>
          <Menu.Dropdown>
            {names.slice(menuFrom).map((name, offset) => {
              const index = menuFrom + offset;
              return (
                <Menu.Item
                  key={name}
                  rightSection={
                    index === current ? <Icon name="check" /> : null
                  }
                  onClick={() => onSelect(index)}
                >
                  {name}
                </Menu.Item>
              );
            })}
          </Menu.Dropdown>
        </Menu>
      )}
    </>
  );
}
