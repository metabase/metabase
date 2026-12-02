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
  const { names, current, onSelect } = group;
  const highlightRef = useRef<HTMLSpanElement>(null);
  const itemRefs = useRef<(HTMLButtonElement | null)[]>([]);

  const moveHighlight = useCallback(() => {
    const item = itemRefs.current[current];
    const highlight = highlightRef.current;
    if (item && highlight) {
      highlight.style.width = `${item.offsetWidth}px`;
      highlight.style.transform = `translateX(${item.offsetLeft}px)`;
    }
  }, [current]);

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
      {names.map((name, index) => (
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
    </>
  );
}
