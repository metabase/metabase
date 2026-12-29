import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import { useToast } from "metabase/common/hooks/use-toast";
import { Alert, Box, Flex, Icon, Switch } from "metabase/ui";

import { Description, Label } from "../../DatabaseFeatureComponents";

export interface DataActionsSectionProps {
  hasDataActionsEnabled: boolean;
  onToggleDataActionsEnabled: (enabled: boolean) => Promise<void>;
  disabled: boolean;
}

export function DataActionsSection({
  hasDataActionsEnabled,
  onToggleDataActionsEnabled,
  disabled,
}: DataActionsSectionProps) {
  const [sendToast] = useToast();

  const handleToggleDataActionsEnabled = async (enabled: boolean) => {
    try {
      await onToggleDataActionsEnabled(enabled);
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`An error occurred`),
        variant: "negative",
      });
    }
  };

  return (
    <div>
      <Flex align="center" justify="space-between" mb="xxs">
        <Label htmlFor="data-actions-toggle">{t`Data actions`}</Label>
        <Box>
          <Switch
            id="data-actions-toggle"
            checked={hasDataActionsEnabled}
            onChange={(e) =>
              handleToggleDataActionsEnabled(e.currentTarget.checked)
            }
            disabled={disabled}
          />
        </Box>
      </Flex>
      <Box maw="22.5rem">
        <Description>
          {t`Allow data actions that use this database to be run. Actions are able to read, write, and possibly delete data.`}
        </Description>
      </Box>
      {disabled && (
        <Box>
          <Alert
            size="compact"
            variant="light"
            icon={<Icon name="info" />}
            mb="lg"
          >
            {t`Data actions can't be enabled when database routing is enabled.`}
          </Alert>
        </Box>
      )}
    </div>
  );
}
