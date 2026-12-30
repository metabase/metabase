/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import { t } from "ttag";

import { PLUGIN_FEATURE_LEVEL_PERMISSIONS } from "metabase/plugins";
import { Popover, type PopoverProps } from "metabase/ui";

import { useSdkQuestionContext } from "../../context";
import { SdkActionIcon } from "../util/SdkActionIcon";

import { DownloadWidget } from "./DownloadWidget";

/**
 * @expand
 * @category InteractiveQuestion
 */
export type InteractiveQuestionDownloadWidgetDropdownProps = PopoverProps;

/**
 * Provides a button that contains a dropdown that shows the `DownloadWidget`.
 *
 * @function
 * @category InteractiveQuestion
 * @param props
 */
export const DownloadWidgetDropdown = ({
  ...popoverProps
}: InteractiveQuestionDownloadWidgetDropdownProps) => {
  const { withDownloads, queryResults } = useSdkQuestionContext();
  const [result] = queryResults ?? [];
  const cannotDownload =
    !!result && !PLUGIN_FEATURE_LEVEL_PERMISSIONS.canDownloadResults(result);

  if (!withDownloads || cannotDownload) {
    return null;
  }

  return (
    <Popover
      {...popoverProps}
      disabled={!withDownloads}
      floatingStrategy="fixed"
      withinPortal={false}
      position="bottom-end"
    >
      <Popover.Target>
        <SdkActionIcon
          tooltip={t`Download results`}
          icon="download"
          data-testid="question-download-widget-button"
        />
      </Popover.Target>
      <Popover.Dropdown>
        <DownloadWidget w="18rem" />
      </Popover.Dropdown>
    </Popover>
  );
};
