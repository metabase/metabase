import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Button, type ButtonProps } from "metabase/ui";
import { transformEdit } from "metabase/urls";
import type { Transform } from "metabase-types/api";

type EditDefinitionButtonProps = {
  transform: Transform;
} & ButtonProps;

export const EditDefinitionButton = ({
  transform,
  ...buttonProps
}: EditDefinitionButtonProps) => {
  return (
    <Button
      component={Link}
      data-testid="edit-definition-button"
      style={{ flexShrink: 0 }}
      to={transformEdit(transform)}
      {...buttonProps}
    >
      {t`Edit definition`}
    </Button>
  );
};
