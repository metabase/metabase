import { useCallback, useEffect, useMemo } from "react";
import _ from "underscore";

import { useLocation, useNavigate } from "metabase/router";

import { DISPLAY_SETTING_KEYS, UNSAVED_SETTING_KEYS } from "./constants";
import { decodeSettings, encodeSettings } from "./url-state";

const NO_SETTINGS: Record<string, unknown> = {};

const omitUnsaved = (settings: Record<string, unknown>) =>
  _.omit(settings, ...UNSAVED_SETTING_KEYS);

const omitDisplay = (settings: Record<string, unknown>) =>
  _.omit(settings, ...DISPLAY_SETTING_KEYS);

type UseStoredSettingsResult<TSettings> = {
  /**
   * The saved settings with the user's changes, or the changes alone for a
   * new analysis. Untrusted: they come from the URL or the card.
   */
  storedSettings: Record<string, unknown>;
  /** Whether the stored settings differ from the saved ones. */
  hasUnsavedChanges: boolean;
  /**
   * Whether an unsaved change is to more than the chart's display, so the
   * analysis no longer runs what was saved.
   */
  hasUnsavedQueryChanges: boolean;
  onChangeSettings: (changes: Partial<TSettings>) => void;
  onDiscardChanges: () => void;
};

/**
 * The settings of an analysis, with unsaved changes kept in the URL hash so a
 * reload keeps them. Each change adds a history entry, so browser back and
 * forward step through changes like undo and redo.
 *
 * The hash is empty while there are no unsaved changes, so a saved analysis's
 * link opens what was saved. Once the saved settings catch up with the hash,
 * as when a save's card comes back, the hash is dropped. Anything that
 * replaces the saved settings and should drop unsaved changes, like restoring
 * a revision, calls `onDiscardChanges`.
 *
 * Settings the URL keeps but a save doesn't, like a drill, aren't unsaved
 * changes, and the hash keeps them while they're set.
 */
export const useStoredSettings = <TSettings>(
  savedSettings: Record<string, unknown> = NO_SETTINGS,
): UseStoredSettingsResult<TSettings> => {
  const location = useLocation();
  const navigate = useNavigate();
  const hash = location.hash.replace(/^#/, "");
  const storedSettings = useMemo(
    () => (hash !== "" ? decodeSettings(hash) : savedSettings),
    [hash, savedSettings],
  );
  const hasUnsavedChanges = !_.isEqual(
    omitUnsaved(storedSettings),
    omitUnsaved(savedSettings),
  );
  const hasUnsavedQueryChanges = !_.isEqual(
    omitDisplay(omitUnsaved(storedSettings)),
    omitDisplay(omitUnsaved(savedSettings)),
  );
  // Whether `settings` are the saved ones, with no unsaved setting set, so the
  // hash can be empty.
  const isSaved = useCallback(
    (settings: Record<string, unknown>) =>
      UNSAVED_SETTING_KEYS.every((key) => settings[key] == null) &&
      _.isEqual(omitUnsaved(settings), omitUnsaved(savedSettings)),
    [savedSettings],
  );

  const navigateToHash = useCallback(
    (hash: string, { replace }: { replace: boolean }) =>
      navigate(
        { pathname: location.pathname, search: location.search, hash },
        { replace },
      ),
    [location.pathname, location.search, navigate],
  );

  const handleChangeSettings = useCallback(
    (changes: Partial<TSettings>) => {
      const newSettings = { ...storedSettings, ...changes };
      if (!_.isEqual(newSettings, storedSettings)) {
        const newHash = isSaved(newSettings) ? "" : encodeSettings(newSettings);
        navigateToHash(newHash, { replace: false });
      }
    },
    [storedSettings, isSaved, navigateToHash],
  );

  const handleDiscardChanges = useCallback(() => {
    if (hash !== "") {
      navigateToHash("", { replace: false });
    }
  }, [hash, navigateToHash]);

  const isHashSaved = hash !== "" && isSaved(storedSettings);
  useEffect(() => {
    if (isHashSaved) {
      navigateToHash("", { replace: true });
    }
  }, [isHashSaved, navigateToHash]);

  return {
    storedSettings,
    hasUnsavedChanges,
    hasUnsavedQueryChanges,
    onChangeSettings: handleChangeSettings,
    onDiscardChanges: handleDiscardChanges,
  };
};
