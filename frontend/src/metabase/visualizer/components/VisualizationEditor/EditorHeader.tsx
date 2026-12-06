import cx from "classnames";
import { t } from "ttag";
import _ from "underscore";

import { useSelector } from "metabase/redux";
import { ActionIcon, Button, Flex, Icon, Text } from "metabase/ui";
import {
  getCurrentVisualizerState,
  getIsDirty,
  getIsRenderable,
} from "metabase/visualizer/selectors";
import type { VisualizerVizDefinition } from "metabase-types/api";

import S from "./EditorHeader.module.css";

/**
 * PROTOTYPE: the top bar of the settings panel in the Floating, Inspector,
 * Sidebar and Direct manipulation versions: a label, Save and close.
 */
export function EditorHeader({
  onSave,
  onClose,
  subView,
}: {
  onSave: (visualization: VisualizerVizDefinition) => void;
  onClose: () => void;
  /**
   * A view opened from a tab ("All dimensions", "Add series"): the bar shows
   * a back button and the view's title, and no Save.
   */
  subView?: { title: string; onBack: () => void };
}) {
  const visualizerState = useSelector(getCurrentVisualizerState);
  const isDirty = useSelector(getIsDirty);
  const isRenderable = useSelector(getIsRenderable);

  const handleSave = () => {
    onSave(
      _.pick(visualizerState, [
        "display",
        "columnValuesMapping",
        "settings",
        "dimensionOverrides",
      ]),
    );
  };

  const closeButton = (
    <ActionIcon
      className={S.Close}
      variant="subtle"
      aria-label={t`Close`}
      data-testid="visualizer-close-button"
      onClick={onClose}
    >
      <Icon name="close" />
    </ActionIcon>
  );

  if (subView) {
    return (
      <Flex
        className={cx(S.Header, S.withBorder)}
        data-testid="visualizer-header"
      >
        <Flex className={S.Back}>
          <ActionIcon
            className={S.Close}
            variant="subtle"
            aria-label={t`Back`}
            onClick={subView.onBack}
          >
            <Icon name="chevronleft" />
          </ActionIcon>
          <Text className={S.Title}>{subView.title}</Text>
        </Flex>
        {closeButton}
      </Flex>
    );
  }

  return (
    <Flex className={S.Header} data-testid="visualizer-header">
      <Text className={S.Title}>{t`Card`}</Text>
      <Flex className={S.Actions}>
        <Button
          variant="light"
          disabled={!isRenderable || !isDirty}
          onClick={handleSave}
        >
          {t`Save`}
        </Button>
        {closeButton}
      </Flex>
    </Flex>
  );
}
