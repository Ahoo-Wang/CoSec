# Shadow windows, propagation, and instances the control plane cannot see

## A shadow window does not close, or `propagation` answers `unknown`

A shadow window that does not close while the control plane logs `Shadow window <w> of change <c> is waiting for
[<instances>]` lost the report of an instance that had reported on it (stopped, scaled down, a Redis failover). Its
evidence is missing, so the window waits for it (`CTL-56`); an instance that still serves reports again within its
report interval. Otherwise the window closes insufficient at `cosec.control.shadow.max-duration`, naming the instance in
`vanished`: publish with the summary acknowledged, or abandon and stage again.

A shadow window that does not close while the control plane logs `Shadow window <w> of change <c> is waiting for the
acknowledgement of [<instances>]` (and `GET /changes/{id}` names them in `shadow.waitingFor`) waits for live instances
that do not acknowledge it (`CTL-10`): an older version (finish the upgrade; its status is no longer live a minute after
it is gone) or an instance that cannot read the staged list (`The staged list cannot be read` in its log, a rising
`cosec.shadow.staged.age`), or one whose status does not decode (`CTL-73`: the control host logs `The status of instance
[<instance>] does not read`, with why, and `cosec.control.shadow.status.unreadable` counts it; a later format is a
newer version mid-upgrade, anything else a corrupt value or a crash-looping instance). A live instance has a status
from the last minute; one cut off from Redis longer is not waited for, and a host with shadowing off writes none. With
`waitingFor` empty it waits for samples: too little traffic on its documents; it closes
insufficient at `max-duration`.

A shadow window that stays blocked has a `CANDIDATE_ERROR`: one instance cannot compile the candidate, usually because
it reads an `ext.*` attribute whose provider runs on the control host but not on that instance. Providers and their
declared types must match on every instance and the control host; the change is never published while blocked.

`propagation` answering `unknown` above 0 means some live instances have no resident record anyone can read
(`CTL-75`), so "no instance is behind" cannot be said yet: instances still on 8.0.0-beta.5 (expected mid-upgrade, no
log line), an instance whose resident write keeps failing (`Writing the resident documents failed` at `WARN` on it,
usually a Redis user without the `shadow:resident` keys), or a record that does not decode (`The resident documents of
instance [<instance>] do not read` at `WARN` on the control host: a newer version, or a corrupt value).

## An instance the control plane cannot see

- `Writing the instance status of instance [<id>] failed: the control plane cannot see this instance among the readers
  of the store ... Allow its Redis user to write ~<s>:shadow:status:<id>, ~<s>:shadow:resident:<id> and
  ~<s>:shadow:instances:*` (`ERROR` once, then `WARN` at most once a minute; `cosec.instance.status.failed` counts;
  `cosecInstanceStatus` shows `failingSince`): every CoSec process with `cosec-cocache` reports its status (`SNP-25`),
  a control-plane host and an IAM service behind a gateway included. The instance keeps serving, but a publish will not
  wait for it: give its Redis user write permission on those keys. `GET /instances` lists who the control plane sees,
  with each one's release; `cosec.control.instances.releases` above 1 is an instance of another release still reading
  the store (within the last hour).
