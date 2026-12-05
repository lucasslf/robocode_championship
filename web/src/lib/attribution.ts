// Attribution display for robots (docs/unclaimed-legacy.md): the
// original author must always be clear. A claimed robot shows its
// owner; an unclaimed legacy robot shows its recorded author and is
// marked unclaimed — never a placeholder account name.
export type Attributable = {
  owner_username?: string | null;
  author_name?: string | null;
  unclaimed?: boolean | null;
};

export function attributionLabel(robot: Attributable): string {
  if (robot.owner_username) {
    return robot.author_name &&
      robot.author_name !== robot.owner_username
      ? `${robot.owner_username} (originally by ${robot.author_name})`
      : robot.owner_username;
  }
  if (robot.author_name) {
    return `${robot.author_name} (unclaimed)`;
  }
  return "—";
}
