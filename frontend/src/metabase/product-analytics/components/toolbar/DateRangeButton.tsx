import { useState } from "react";
import _ from "underscore";

import {
  type DatePickerOperator,
  getDateFilterDisplayName,
} from "metabase/date-filters";
import { DatePicker } from "metabase/querying/common/components/DatePicker";
import { Button, Icon, Popover } from "metabase/ui";
import type { AnalysisDateRange } from "metabase-lib/analysis";

/**
 * The specific date operators. The picker always offers relative dates, and an
 * exclusion, like weekends, isn't a date range.
 */
const DATE_RANGE_OPERATORS: DatePickerOperator[] = ["=", ">", "<", "between"];

type DateRangeButtonProps = {
  value: AnalysisDateRange;
  onChange: (value: AnalysisDateRange) => void;
};

export const DateRangeButton = ({ value, onChange }: DateRangeButtonProps) => {
  const [isOpened, setIsOpened] = useState(false);

  return (
    <Popover opened={isOpened} position="bottom-end" onChange={setIsOpened}>
      <Popover.Target>
        <Button
          variant="default"
          leftSection={<Icon name="calendar" />}
          onClick={() => setIsOpened(!isOpened)}
        >
          {getDateFilterDisplayName(value)}
        </Button>
      </Popover.Target>
      <Popover.Dropdown>
        <DatePicker
          value={value}
          availableOperators={DATE_RANGE_OPERATORS}
          onChange={(newValue) => {
            if (newValue.type !== "exclude" && !_.isEqual(newValue, value)) {
              onChange(newValue);
            }
            setIsOpened(false);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
};
