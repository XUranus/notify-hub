interface Props {
  T: Record<string, string>
}

// Shown between window paint and the first resolved view: covers the config
// check plus the initial message load so the dashboard only ever mounts with
// data already in place.
export function BootView({ T }: Props) {
  return (
    <div className="view active view-enter" id="viewBoot">
      <div className="boot-ring" />
      <div className="boot-label">{T.loading}</div>
    </div>
  )
}
