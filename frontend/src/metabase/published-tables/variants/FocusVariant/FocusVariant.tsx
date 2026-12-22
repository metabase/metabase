import { useState } from "react";
import { t } from "ttag";

import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Button, Flex, Icon, Tooltip } from "metabase/ui";

import { PublishedTableAbout } from "../../components/PublishedTableAbout/PublishedTableAbout";
import { PublishedTableHeader } from "../../components/PublishedTableHeader/PublishedTableHeader";
import { TabContent } from "../../components/TabContent/TabContent";
import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { TableListCard } from "../ListVariant/ListVariant";

interface FocusVariantProps extends VariantProps {
  withSegmentPicker?: boolean;
  showAllColumns?: boolean;
  isRefined?: boolean;
  withPillHeaders?: boolean;
}

/**
 * The rows get the full width. The side panel is closed until the info
 * button beside Explore opens it.
 */
export function FocusVariant({
  table,
  tab,
  withSegmentPicker,
  showAllColumns,
  isRefined,
  withPillHeaders,
}: FocusVariantProps) {
  const [isAboutOpen, setIsAboutOpen] = useState(false);
  const label = isAboutOpen ? t`Hide details` : t`Show details`;

  return (
    <PageContainer data-testid="published-table-page" gap="xxl" pb="0.5rem">
      <PublishedTableHeader
        table={table}
        tab={tab}
        isCompact={isRefined && !withPillHeaders}
        actions={
          // The side panel belongs to the Overview tab.
          tab === "overview" && (
            <Tooltip label={label}>
              {/* The same kind of button as Explore beside it, so the two
                  share a height and a hover. */}
              <Button
                px="sm"
                c={isAboutOpen ? "core-brand" : undefined}
                aria-label={label}
                aria-pressed={isAboutOpen}
                aria-expanded={isAboutOpen}
                data-testid="about-toggle"
                onClick={() => setIsAboutOpen((isOpen) => !isOpen)}
              >
                <Icon name="info" />
              </Button>
            </Tooltip>
          )
        }
      />
      <Flex flex={1} gap="lg" mih={480}>
        {tab === "overview" ? (
          <TableListCard
            table={table}
            withSegmentPicker={withSegmentPicker}
            showAllColumns={showAllColumns}
            isRefined={isRefined}
            withPillHeaders={withPillHeaders}
            sidePanel={isAboutOpen && <PublishedTableAbout table={table} />}
          />
        ) : (
          <TabContent table={table} tab={tab} />
        )}
      </Flex>
    </PageContainer>
  );
}
