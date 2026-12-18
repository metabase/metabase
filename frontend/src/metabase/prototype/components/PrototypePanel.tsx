// PROTOTYPE: the floating panel that switches between the versions of a
// prototype. A Leva panel with one vertical menu per `segmented` prototype
// setting; a click on a menu item shows that version.
//
// - Drag it by the title bar. The arrow in the title bar collapses it to the
//   bar alone. ⌥P hides it completely (for screenshots).
// - Where it sits and whether it's collapsed are remembered per person.
// - The menus read and write the prototype settings themselves, so the panel
//   and the "Prototype settings" menu always agree.
//
// Mounted once in app.tsx, next to <GlobalStyles />. It needs ../leva-csp,
// which ../index.ts imports first.

import { Leva, useControls } from "leva";
import { createPlugin, useInputContext } from "leva/plugin";
import { useEffect, useMemo, useState } from "react";

import type {
  BooleanPrototypeSetting,
  SegmentedPrototypeSetting,
} from "../types";
import { usePrototypeSetting } from "../use-prototype-setting";

import S from "./PrototypePanel.module.css";

const STORAGE_KEY = "metabase-prototype-panel";
const PANEL_WIDTH = 200;
// Leva puts the panel 10px from the top right corner. This offset moves it
// below the app bar, so it doesn't cover search and the "New" button.
const DEFAULT_POSITION: Position = { x: 0, y: 56 };

type Position = { x: number; y: number };
type PanelState = { position: Position; isCollapsed: boolean };

interface PrototypePanelProps {
  /** One menu per setting, in this order. */
  settings: readonly SegmentedPrototypeSetting[];
  /** One switch per setting, under the menus, in this order. */
  toggles?: readonly BooleanPrototypeSetting[];
  /** Shown in the title bar. */
  title?: string;
}

type VersionMenuSettings = {
  setting: SegmentedPrototypeSetting;
  /** The setting's label above the items: needed when there are several menus. */
  hasHeading: boolean;
};

function VersionMenu() {
  const { settings } = useInputContext<{ settings: VersionMenuSettings }>();
  const { setting, hasHeading } = settings;
  const [value, setValue] = usePrototypeSetting(setting);

  return (
    <div
      className={S.menu}
      role="radiogroup"
      aria-label={setting.label}
      data-testid="prototype-version-menu"
    >
      {hasHeading && <div className={S.heading}>{setting.label}</div>}
      {setting.options.map((option) => (
        <button
          key={option.value}
          type="button"
          role="radio"
          aria-checked={option.value === value}
          className={S.item}
          onClick={() => setValue(option.value)}
        >
          {option.label}
        </button>
      ))}
    </div>
  );
}

// A Leva input that renders the menu. Leva needs a value to store, but nothing
// reads it: the menu uses the prototype setting directly.
const versionMenu = createPlugin<
  VersionMenuSettings,
  string,
  VersionMenuSettings
>({
  component: VersionMenu,
  normalize: (input) => ({ value: input.setting.key, settings: input }),
});

type SettingToggleSettings = {
  setting: BooleanPrototypeSetting;
};

function SettingToggle() {
  const { settings } = useInputContext<{ settings: SettingToggleSettings }>();
  const { setting } = settings;
  const [value, setValue] = usePrototypeSetting(setting);

  return (
    <button
      type="button"
      role="switch"
      aria-checked={value}
      className={S.toggle}
      title={setting.description}
      data-testid="prototype-setting-toggle"
      onClick={() => setValue(!value)}
    >
      <span className={S.toggleLabel}>{setting.label}</span>
      <span className={S.toggleTrack} />
    </button>
  );
}

// A Leva input that renders the switch. Like the menus, it uses the prototype
// setting directly; the value Leva stores is not read. The setting is wrapped
// in an object because Leva takes a top-level `label` for itself.
const settingToggle = createPlugin<
  SettingToggleSettings,
  string,
  SettingToggleSettings
>({
  component: SettingToggle,
  normalize: (input) => ({ value: input.setting.key, settings: input }),
});

const NO_TOGGLES: readonly BooleanPrototypeSetting[] = [];

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function storedNumber(value: unknown, fallback: number): number {
  return typeof value === "number" && Number.isFinite(value) ? value : fallback;
}

/** Keeps the title bar inside the window, e.g. after the window got smaller. */
function clampPosition({ x, y }: Position): Position {
  const minX = Math.min(0, -(window.innerWidth - PANEL_WIDTH - 20));
  const maxY = Math.max(0, window.innerHeight - 60);
  return {
    x: Math.min(0, Math.max(minX, x)),
    y: Math.min(maxY, Math.max(0, y)),
  };
}

function readPanelState(): PanelState {
  let stored: unknown;
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    stored = raw ? JSON.parse(raw) : undefined;
  } catch {
    // storage blocked or not JSON: start from the defaults
  }
  const record = isRecord(stored) ? stored : {};
  const position = isRecord(record.position) ? record.position : {};
  return {
    position: clampPosition({
      x: storedNumber(position.x, DEFAULT_POSITION.x),
      y: storedNumber(position.y, DEFAULT_POSITION.y),
    }),
    isCollapsed: record.isCollapsed === true,
  };
}

function writePanelState(state: PanelState) {
  try {
    window.localStorage.setItem(STORAGE_KEY, JSON.stringify(state));
  } catch {
    // storage full or blocked: the panel just won't remember where it was
  }
}

export function PrototypePanel({
  settings,
  toggles = NO_TOGGLES,
  title = "Prototype",
}: PrototypePanelProps) {
  const initialState = useMemo(readPanelState, []);
  const [position, setPosition] = useState(initialState.position);
  const [isCollapsed, setIsCollapsed] = useState(initialState.isCollapsed);
  const [isHidden, setIsHidden] = useState(false);

  useControls(() => {
    const controls: [
      string,
      ReturnType<typeof versionMenu> | ReturnType<typeof settingToggle>,
    ][] = [
      ...settings.map((setting): [string, ReturnType<typeof versionMenu>] => [
        setting.key,
        versionMenu({ setting, hasHeading: settings.length > 1 }),
      ]),
      ...toggles.map((setting): [string, ReturnType<typeof settingToggle>] => [
        setting.key,
        settingToggle({ setting }),
      ]),
    ];
    return Object.fromEntries(controls);
  }, [settings, toggles]);

  useEffect(() => {
    writePanelState({ position, isCollapsed });
  }, [position, isCollapsed]);

  // ⌥P hides the panel and brings it back.
  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.altKey && !event.metaKey && !event.ctrlKey) {
        if (event.code === "KeyP") {
          event.preventDefault();
          setIsHidden((hidden) => !hidden);
        }
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, []);

  return (
    <Leva
      hidden={isHidden}
      collapsed={{ collapsed: isCollapsed, onChange: setIsCollapsed }}
      titleBar={{
        title,
        filter: false,
        position,
        onDragEnd: ({ x = 0, y = 0 }) => setPosition(clampPosition({ x, y })),
      }}
      hideCopyButton
      theme={{ sizes: { rootWidth: `${PANEL_WIDTH}px` } }}
    />
  );
}
