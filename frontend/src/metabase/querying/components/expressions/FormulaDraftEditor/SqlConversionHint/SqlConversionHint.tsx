import { jt, t } from "ttag";

import { Box, UnstyledButton } from "metabase/ui";

import S from "./SqlConversionHint.module.css";

type SqlConversionHintProps = {
  canConvert: boolean;
  onConvert: () => void;
};

export function SqlConversionHint({
  canConvert,
  onConvert,
}: SqlConversionHintProps) {
  const column = t`[Column]`;
  const columnSyntax = <CodeText key="column">{column}</CodeText>;
  const functionSyntax = (
    <CodeText key="function">{`isNull(${column})`}</CodeText>
  );

  return (
    <>
      {jt`Custom expressions use their own syntax: ${columnSyntax} for columns, and functions like ${functionSyntax}.`}
      {canConvert && (
        <>
          {" "}
          <UnstyledButton
            c="inherit"
            fz="inherit"
            lh="inherit"
            fw="bold"
            td="underline"
            onClick={onConvert}
          >
            {t`Convert to a custom expression`}
          </UnstyledButton>
        </>
      )}
    </>
  );
}

function CodeText({ children }: { children: string }) {
  return (
    <Box component="code" className={S.code} bg="background_surface-secondary">
      {children}
    </Box>
  );
}
