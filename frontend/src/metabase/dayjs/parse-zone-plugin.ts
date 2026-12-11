import type { ConfigType, Dayjs, OptionType, PluginFunc } from "dayjs";

// This is the copy of https://github.com/iamkun/dayjs/pull/2060 which implements parseZone
// which we rely on when using momentjs so we need this plugin to be able to migrate from momentjs
// @authors: LucaColonnello and all contributors from https://github.com/iamkun/dayjs/issues/651#issuecomment-763033265
// The colon is made optional with ':?' to support both '+0100' and '+01:00' timezone formats.

const REGEX_TIMEZONE_OFFSET_FORMAT = /^(.*)([+-])(\d{2}):?(\d{2})|(Z)$/;

const parseOffset = (dateString: string): RegExpMatchArray | null =>
  dateString.match(REGEX_TIMEZONE_OFFSET_FORMAT);

const MS_PER_MINUTE = 60 * 1000;
const MS_PER_DAY = 24 * 60 * MS_PER_MINUTE;

const clientTimezoneOffsetAt = (timestamp: number): number => {
  const date = new Date(timestamp);
  const localFieldsAsUtc = new Date(0);
  localFieldsAsUtc.setUTCFullYear(
    date.getFullYear(),
    date.getMonth(),
    date.getDate(),
  );
  localFieldsAsUtc.setUTCHours(
    date.getHours(),
    date.getMinutes(),
    date.getSeconds(),
    date.getMilliseconds(),
  );
  return (timestamp - localFieldsAsUtc.getTime()) / MS_PER_MINUTE;
};

const clientTimezoneOffsetForWallClock = (
  instant: number,
  offset: number,
): number => {
  const wallClockAsUtc = instant + offset * MS_PER_MINUTE;
  const nearbyClientTimezoneOffsets = [
    clientTimezoneOffsetAt(instant - 2 * MS_PER_DAY),
    clientTimezoneOffsetAt(instant + 2 * MS_PER_DAY),
  ];
  const clientTimezoneOffsetShowingWallClock = nearbyClientTimezoneOffsets.find(
    (clientTimezoneOffset) =>
      clientTimezoneOffsetAt(
        wallClockAsUtc + clientTimezoneOffset * MS_PER_MINUTE,
      ) === clientTimezoneOffset,
  );
  return (
    clientTimezoneOffsetShowingWallClock ??
    Math.max(...nearbyClientTimezoneOffsets)
  );
};

type PinnedWallClock = {
  storedTimestamp: number;
  wallClockAsUtc: number;
};

type ParseZoneInternals = Dayjs & {
  $d: Date;
  $L: string;
  $offset?: number;
  $x?: { pinnedWallClock?: PinnedWallClock };
  $y: number;
  $M: number;
  $D: number;
  $W: number;
  $H: number;
  $m: number;
  $s: number;
  $ms: number;
};

type ParseZonePrototype = ParseZoneInternals & {
  parse: (
    this: ParseZoneInternals,
    config: { x?: ParseZoneInternals["$x"] },
  ) => void;
  init: (this: ParseZoneInternals) => void;
};

type FixedOffsetWallClock = {
  wallClockAsUtc: number;
  offset: number;
};

const fixedOffsetWallClockOf = (
  value: ParseZoneInternals,
): FixedOffsetWallClock | undefined => {
  const pinnedWallClock = value.$x?.pinnedWallClock;
  if (
    pinnedWallClock === undefined ||
    pinnedWallClock.storedTimestamp !== value.$d.getTime() ||
    value.$offset === undefined
  ) {
    return undefined;
  }
  return {
    wallClockAsUtc: pinnedWallClock.wallClockAsUtc,
    offset: value.$offset,
  };
};

const formatOffset = (parsedOffset: RegExpMatchArray): number => {
  const [, , sign, tzHour, tzMinute] = parsedOffset;
  const uOffset = parseInt(tzHour, 10) * 60 + parseInt(tzMinute, 10);
  return sign === "+" ? uOffset : -uOffset;
};

/**
 * decorates dayjs in order to keep the utcOffset of the given date string
 * natively dayjs auto-converts to local time & losing utcOffset info.
 *
 * This plugins depends on the UTC plugin. To support the custom format option,
 * you will need the CustomParseFormat plugin too.
 */

const pluginFunc: PluginFunc = (_option, dayjsClass, dayjsFactory) => {
  // dayjs keeps parse, init and the $-fields on its prototype without declaring them in its types
  const proto = dayjsClass.prototype as ParseZonePrototype;

  const fixedOffsetValue = (
    wallClockAsUtc: number,
    offset: number,
    locale?: string,
  ): Dayjs => {
    const instant = wallClockAsUtc - offset * MS_PER_MINUTE;
    const storedTimestamp =
      wallClockAsUtc +
      clientTimezoneOffsetForWallClock(instant, offset) * MS_PER_MINUTE;
    return dayjsFactory(storedTimestamp, {
      locale,
      // @ts-expect-error OptionType has no $offset or x; the utc plugin reads $offset, and this plugin reads $x.pinnedWallClock
      $offset: offset,
      x: { pinnedWallClock: { storedTimestamp, wallClockAsUtc } },
    });
  };

  const inOwnOffset = (operation: (this: Dayjs, ...args: never[]) => Dayjs) =>
    function (this: ParseZoneInternals, ...args: unknown[]): Dayjs {
      // The wrapper forwards the arguments of whichever overload of the wrapped method was called, unchanged
      const forwardedArgs = args as never[];
      const fixedOffsetWallClock = fixedOffsetWallClockOf(this);
      if (fixedOffsetWallClock === undefined) {
        return operation.apply(this, forwardedArgs);
      }
      const { wallClockAsUtc, offset } = fixedOffsetWallClock;
      const wallClock = dayjsFactory(wallClockAsUtc, {
        utc: true,
        locale: this.$L,
      });
      const movedWallClock = operation.apply(wallClock, forwardedArgs);
      return fixedOffsetValue(movedWallClock.valueOf(), offset, this.$L);
    };

  const parseInClientZone = proto.parse;
  proto.parse = function (config) {
    if (config.x?.pinnedWallClock !== undefined) {
      this.$x = config.x;
    }
    parseInClientZone.call(this, config);
  };

  const initInClientZone = proto.init;
  proto.init = function () {
    const fixedOffsetWallClock = fixedOffsetWallClockOf(this);
    if (fixedOffsetWallClock === undefined) {
      initInClientZone.call(this);
      return;
    }
    const wallClock = new Date(fixedOffsetWallClock.wallClockAsUtc);
    this.$y = wallClock.getUTCFullYear();
    this.$M = wallClock.getUTCMonth();
    this.$D = wallClock.getUTCDate();
    this.$W = wallClock.getUTCDay();
    this.$H = wallClock.getUTCHours();
    this.$m = wallClock.getUTCMinutes();
    this.$s = wallClock.getUTCSeconds();
    this.$ms = wallClock.getUTCMilliseconds();
  };

  const valueOfInClientZone = proto.valueOf;
  proto.valueOf = function () {
    const fixedOffsetWallClock = fixedOffsetWallClockOf(this);
    return fixedOffsetWallClock === undefined
      ? valueOfInClientZone.call(this)
      : fixedOffsetWallClock.wallClockAsUtc -
          fixedOffsetWallClock.offset * MS_PER_MINUTE;
  };

  proto.startOf = inOwnOffset(proto.startOf);
  proto.set = inOwnOffset(proto.set);
  proto.add = inOwnOffset(proto.add);

  dayjsFactory.parseZone = function (
    date?: ConfigType,
    format?: OptionType,
    locale?: string,
    strict?: boolean,
  ): Dayjs {
    let parsedFormat = format;
    if (typeof parsedFormat === "string") {
      parsedFormat = { format: parsedFormat };
    }
    if (typeof date !== "string") {
      return dayjsFactory(date, parsedFormat, locale, strict);
    }
    const match = parseOffset(date);
    if (match === null) {
      return dayjsFactory(date, { utc: true }, locale, strict);
    }
    if (match[0] === "Z") {
      return dayjsFactory(
        date,
        {
          utc: true,
          // Unjustified type cast. FIXME
          ...(parsedFormat as object),
        },
        locale,
        strict,
      );
    }
    const [, dateTime] = match;
    const offset = formatOffset(match);

    // Fix millisecond parsing for timestamps with fewer than 3 decimal places
    // related issue https://github.com/iamkun/dayjs/issues/2459
    let adjustedDateTime = dateTime;
    const millisecondsMatch = dateTime.match(/(\.\d{1,2})$/);
    if (millisecondsMatch) {
      const [, ms] = millisecondsMatch;
      // Pad milliseconds to 3 digits (e.g., .01 -> .010, .1 -> .100)
      const paddedMs = ms.padEnd(4, "0"); // .xxx format
      adjustedDateTime = dateTime.replace(/\.\d{1,2}$/, paddedMs);
    }

    const parsedViaClientZone = dayjsFactory(
      adjustedDateTime,
      {
        // @ts-expect-error $offset is not defined in type definition, we'll keep it for guaranteed compatibility after migrating to ts
        $offset: offset,
        // Unjustified type cast. FIXME
        ...(parsedFormat as object),
      },
      locale,
      strict,
    );
    const instant = new Date(date).getTime();
    if (
      Number.isNaN(instant) ||
      parsedViaClientZone.valueOf() === instant ||
      !parsedViaClientZone.isValid()
    ) {
      return parsedViaClientZone;
    }

    return fixedOffsetValue(instant + offset * MS_PER_MINUTE, offset, locale);
  };
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default pluginFunc;
