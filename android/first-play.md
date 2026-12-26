# Keep the first Play alive when the screen locks

A screen can stop before the service binds, or during the first song lookup.
PlaybackBinding holds the first case only in composition. In the second case
selectQueue can suspend before replaceSelection, so SessionSurfacePlayer
has no current item to advertise. Losing the last binding can close the
controller in either case.

## Start at the tap

1. Give each song selection an account ID and a generation. At the user
   gesture, while the activity is still visible, request a foreground start
   of PlaybackService. Do this even when the service is already bound. Keep
   the pending selection in process memory until the service takes it.
   Pass only the generation in the intent. A redelivered intent without a
   matching live request must stop without playing.
2. Promote immediately with a media playback notification using the selected
   title and the existing session controls. When already bound, promote in
   the same main thread turn. On a cold start, promote at service entry
   before opening stores, validating the server or resolving metadata.
   Catch refusal both at the request and at promotion. On refusal abandon
   that selection, release the start and report through the existing
   playback failure path. Never retry promotion from the background.
3. Give SessionSurfacePlayer a temporary one-item buffering timeline tied
   to that generation. Keep the saved queue untouched until the controller
   accepts the selection. Route Pause and Stop to the pending start too.
   Transfer notification ownership to the regular session only once its
   real timeline and foreground notification are in place. Use the same
   notification ID so there is no second notification or gap in ownership.
4. Bound the lookup, including waits for contact. On cancellation, timeout,
   error, account change or teardown, clear the pending item and remove
   its notification and started-service ownership. Guard cleanup by
   generation and start ID so a late callback cannot stop a newer song.
   Preserve any existing playing session through a failed replacement.

Check on a device with a slow first song, locking immediately after the tap
both before binding and after binding. Check Pause, refusal, an unreachable
server and a second selection during lookup. Only the latest accepted song
should play, with a single notification and none left after a failed cold start.
