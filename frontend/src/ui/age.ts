const WORDS = new Intl.RelativeTimeFormat("en", { numeric: "auto" });

/** How old something is, in whole days: "today", "yesterday", "12 days ago". */
export function age(time: string): string {
  const midnight = (date: Date) => Date.UTC(date.getFullYear(), date.getMonth(), date.getDate());
  return WORDS.format(Math.round((midnight(new Date(time)) - midnight(new Date())) / 86_400_000), "day");
}
