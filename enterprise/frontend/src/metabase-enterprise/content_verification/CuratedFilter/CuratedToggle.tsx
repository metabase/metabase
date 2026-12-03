import { ActionIcon, Icon, Tooltip } from "metabase/ui";

export const CuratedToggle = ({
  curated,
  handleCuratedFilterChange,
  labelWhenOn,
  labelWhenOff,
}: {
  curated?: boolean;
  handleCuratedFilterChange: (val: boolean) => void;
  labelWhenOn: string;
  labelWhenOff: string;
}) => {
  const buttonLabel = curated ? labelWhenOn : labelWhenOff;
  return (
    <Tooltip label={buttonLabel} position="bottom">
      <ActionIcon
        variant="subtle"
        aria-label={buttonLabel}
        aria-selected={curated}
        role="switch"
        onClick={() => handleCuratedFilterChange(!curated)}
        c={curated ? "core-brand" : "text-primary"}
      >
        <Icon name="verified" />
      </ActionIcon>
    </Tooltip>
  );
};
