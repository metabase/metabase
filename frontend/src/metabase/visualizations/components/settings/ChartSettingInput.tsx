import debounce from "lodash.debounce";
import {
  type ReactNode,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import { TextInput } from "metabase/ui";

interface ChartSettingInputProps {
  "aria-label"?: string;
  value: string | undefined;
  placeholder: string;
  title?: string;
  onChange: (value: string) => void;
  id?: string;
  disabled?: boolean;
  leftSection?: ReactNode;
  rightSection?: ReactNode;
}

export const ChartSettingInput = ({
  "aria-label": ariaLabel,
  value,
  onChange,
  placeholder,
  title,
  id,
  disabled,
  leftSection,
  rightSection,
}: ChartSettingInputProps) => {
  const [inputValue, setInputValue] = useState(value ?? "");

  const onChangeRef = useRef(onChange);
  useLayoutEffect(() => {
    onChangeRef.current = onChange;
  }, [onChange]);
  const onChangeDebounced = useMemo(
    () => debounce((value: string) => onChangeRef.current(value), 400),
    [],
  );

  useLayoutEffect(() => {
    setInputValue(value ?? "");
    return () => onChangeDebounced.cancel();
  }, [value, onChangeDebounced]);

  return (
    <TextInput
      id={id}
      data-testid={id}
      aria-label={ariaLabel}
      placeholder={placeholder}
      title={title}
      disabled={disabled}
      leftSection={leftSection}
      leftSectionPointerEvents={leftSection == null ? undefined : "all"}
      rightSection={rightSection}
      rightSectionPointerEvents={rightSection == null ? undefined : "all"}
      value={inputValue}
      onChange={(e) => {
        setInputValue(e.target.value);
        onChangeDebounced(e.target.value);
      }}
      onBlur={() => {
        if (inputValue != null && inputValue !== (value || "")) {
          onChangeDebounced.cancel();
          onChangeRef.current(inputValue);
        }
      }}
    />
  );
};
