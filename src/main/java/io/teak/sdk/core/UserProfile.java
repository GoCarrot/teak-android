package io.teak.sdk.core;

import java.security.InvalidParameterException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import androidx.annotation.NonNull;
import io.teak.sdk.Helpers;
import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.TeakEvent;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.event.RemoteConfigurationEvent;
import io.teak.sdk.json.JSONObject;

public class UserProfile extends Request {
    private final Map<String, Object> stringAttributes;
    private final Map<String, Object> numberAttributes;
    private final String context;

    // Numbers each payload so the server can order overlapping sends. A resend of a payload keeps its number.
    private int profileSeq = 0;
    private long firstSetTime = 0L;
    private ScheduledFuture<?> scheduledSend;

    UserProfile(@NonNull Session session, @NonNull Map<String, Object> userProfile) {
        super(RemoteConfiguration.getHostnameForEndpoint("/me/profile", Request.remoteConfiguration), "/me/profile", new HashMap<>(), session, null, true);

        if (!(userProfile.get("context") instanceof String)) {
            throw new InvalidParameterException("User Profile value 'context' is not a String");
        }
        if (!(userProfile.get("string_attributes") instanceof Map)) {
            throw new InvalidParameterException("User Profile value 'string_attributes' is not a Map");
        }
        if (!(userProfile.get("number_attributes") instanceof Map)) {
            throw new InvalidParameterException("User Profile value 'number_attributes' is not a Map");
        }

        // Insert JSONObject.NULL so that we feed the server what it wants
        @SuppressWarnings("unchecked")
        Map<String, Object> string_attributes = (Map<String, Object>) userProfile.get("string_attributes");
        for (String key : string_attributes.keySet()) {
            if (string_attributes.get(key) == null) {
                string_attributes.put(key, JSONObject.NULL);
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> number_attributes = (Map<String, Object>) userProfile.get("number_attributes");
        for (String key : number_attributes.keySet()) {
            if (number_attributes.get(key) == null) {
                number_attributes.put(key, JSONObject.NULL);
            }
        }

        this.stringAttributes = string_attributes;
        this.numberAttributes = number_attributes;
        this.context = (String) userProfile.get("context");
    }

    @Override
    public void run() {
        // If this has no scheduledSend then it has no pending updates
        if (this.scheduledSend != null) {
            this.scheduledSend.cancel(false);
            this.scheduledSend = null;

            this.payload.put("context", this.context);
            this.payload.put("string_attributes", this.stringAttributes);
            this.payload.put("number_attributes", this.numberAttributes);

            final long msElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - this.firstSetTime);
            this.payload.put("ms_since_first_event", msElapsed);

            this.payload.put("profile_seq", ++this.profileSeq);

            renewRequestId();
            super.run();

            this.firstSetTime = 0;
        }
    }

    // A retry re-sends this profile under the same profile_seq, bypassing the gate in run() that a retry
    // would otherwise hit with no pending send. A newer send carries the whole attribute set, so it
    // replaces the retry.
    @Override
    protected void scheduleRetry(long delayMs) {
        final int seq = this.profileSeq;
        TeakCore.operationQueue.schedule(() -> {
            if (seq == this.profileSeq) {
                UserProfile.super.run();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    // Property writes go to the profile of the player identified now. Made while there isn't one, they're
    // held, in order, until the next one is. Only touched on TeakCore.operationQueue, the queue the
    // profile is changed and sent on, so a write made before the session ends is in its flush.
    private static UserProfile current;
    private static final ArrayList<Write> held = new ArrayList<>();

    private interface Write {
        void applyTo(@NonNull UserProfile profile);
    }

    public static void setCurrentNumericAttribute(@NonNull String key, double value) {
        write(profile -> profile.setNumericAttribute(key, value));
    }

    public static void setCurrentStringAttribute(@NonNull String key, String value) {
        write(profile -> profile.setStringAttribute(key, value));
    }

    private static void write(@NonNull Write write) {
        TeakCore.operationQueue.execute(() -> {
            if (current != null) {
                write.applyTo(current);
            } else {
                held.add(write);
            }
        });
    }

    // A null profile drops the held writes, since there's nothing to apply them to
    static void activate(final UserProfile profile) {
        TeakCore.operationQueue.execute(() -> {
            current = profile;
            if (profile != null) {
                for (Write write : held) {
                    write.applyTo(profile);
                }
            } else if (!held.isEmpty()) {
                Teak.log.w("user_profile.held_writes_dropped", "No player profile to apply property writes to", Helpers.mm.h("count", held.size()));
            }
            held.clear();
        });
    }

    // Writes queued before this still go to the profile
    static void deactivate(final UserProfile profile) {
        TeakCore.operationQueue.execute(() -> {
            if (current == profile) {
                current = null;
            }
        });
    }

    // The setters change the profile in place, so they run on TeakCore.operationQueue, where the send runs
    public void setNumericAttribute(@NonNull String key, double value) {
        setAttribute(this.numberAttributes, key, value);
    }

    public void setStringAttribute(@NonNull String key, String value) {
        setAttribute(this.stringAttributes, key, value);
    }

    private void setAttribute(@NonNull final Map<String, Object> map, @NonNull final String key, @NonNull final Object value) {
        if (map.containsKey(key)) {
            boolean safeNotEqual = true;
            try {
                safeNotEqual = !value.equals(map.get(key));
            } catch (Exception ignored) {
            }

            if (safeNotEqual) {
                if (this.scheduledSend != null) {
                    this.scheduledSend.cancel(false);
                }

                // Update value
                map.put(key, value);

                if (this.firstSetTime == 0) {
                    this.firstSetTime = System.nanoTime();
                }

                // A change made in the background goes now
                final long delayMs = this.session.isExpiring() ? 0L : (long) (this.batch.time * 1000.0f);
                this.scheduledSend = TeakCore.operationQueue.schedule(this, delayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    static {
        TeakEvent.addEventListener(event -> {
            if (event.eventType.equals(RemoteConfigurationEvent.Type)) {
                RemoteConfiguration remoteConfiguration = ((RemoteConfigurationEvent) event).remoteConfiguration;
            }
        });
    }
}
