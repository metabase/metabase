import cx from "classnames";
import { type JSX, useEffect, useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { MetabotLogo } from "metabase/common/components/MetabotLogo";
import animationStyles from "metabase/css/core/animation.module.css";
import { getUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";
import { Flex, Text, Tooltip } from "metabase/ui";

import S from "./HomeGreeting.module.css";

export const HomeGreeting = (): JSX.Element | null => {
  const user = useSelector(getUser);
  const showGreeting = useSetting("show-metabot");
  const name = user?.first_name;
  const message = useMemo(() => getMessage(name), [name]);

  if (!showGreeting) {
    return null;
  }

  return (
    <Flex align="center">
      <MetabotGreeting />
      <Text
        component="span"
        data-testid="greeting-message"
        c="text-primary"
        fw={700}
        lh="1.5rem"
        fz={{ base: "1.125rem", xl: "1.25rem" }}
        ml="0.5rem"
      >
        {message}
      </Text>
    </Flex>
  );
};

const getMessage = (name: string | null | undefined): string => {
  const namePart = name ? `, ${name}` : "";
  const options = [
    t`Hey there${namePart}`,
    t`How's it going${namePart}?`,
    t`Howdy${namePart}`,
    t`Greetings${namePart}`,
    t`Good to see you${namePart}`,
  ];

  return _.sample(options) ?? "";
};

export const MetabotGreeting = () => {
  const [isCooling, setIsCooling] = useState(false);
  const [isCool, setIsCool] = useState(false);

  useEffect(() => {
    let buffer: string[] = [];
    let startAnimation: ReturnType<typeof setTimeout> | undefined;
    let finishAnimation: ReturnType<typeof setTimeout> | undefined;

    const handleKeyDown = (event: KeyboardEvent) => {
      buffer = [...buffer, event.key].slice(-10);
      if (isCoolEnough(buffer)) {
        startAnimation = setTimeout(() => setIsCooling(true), 1);
        finishAnimation = setTimeout(() => setIsCool(true), 300);
        window.removeEventListener("keydown", handleKeyDown);
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => {
      window.removeEventListener("keydown", handleKeyDown);
      clearTimeout(startAnimation);
      clearTimeout(finishAnimation);
    };
  }, []);

  return (
    <Tooltip
      label={t`Don't tell anyone, but you're my favorite.`}
      position="bottom"
    >
      <div className={S.greetingLogoContainer}>
        <MetabotLogo
          className={cx(S.greetingLogo, animationStyles.SpinOut, {
            [S.isCool]: isCool,
            [S.isNotCool]: !isCool,
            [animationStyles.SpinOutActive]: isCooling,
          })}
          variant="cool"
        />
        <MetabotLogo
          className={cx(S.greetingLogo, animationStyles.SpinOut, {
            [S.isCool]: !isCool,
            [S.isNotCool]: isCool,
            [animationStyles.SpinOutActive]: isCooling,
          })}
          variant="happy"
        />
      </div>
    </Tooltip>
  );
};

const isCoolEnough = (buffer: string[]) => {
  const currentBuffer = buffer.join("");
  return (
    currentBuffer ===
    "ArrowUpArrowUpArrowDownArrowDownArrowLeftArrowRightArrowLeftArrowRightba"
  );
};
