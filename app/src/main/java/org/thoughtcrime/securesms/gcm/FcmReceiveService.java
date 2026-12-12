package org.thoughtcrime.securesms.gcm;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.auth.SupabaseAuthActivity;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.supabase.SupabasePushRegistration;
import org.thoughtcrime.securesms.jobs.FcmRefreshJob;
import org.thoughtcrime.securesms.jobs.SubmitRateLimitPushChallengeJob;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.registration.fcm.PushChallengeRequest;
import org.thoughtcrime.securesms.util.NetworkUtil;
import org.thoughtcrime.securesms.util.SignalLocalMetrics;

import java.util.Locale;

public class FcmReceiveService extends FirebaseMessagingService {

  private static final String TAG = Log.tag(FcmReceiveService.class);

  @Override
  public void onMessageReceived(RemoteMessage remoteMessage) {
    Log.i(TAG, String.format(Locale.US,
                             "onMessageReceived() ID: %s, Delay: %d (Server offset: %d), Priority: %d, Original Priority: %d, Network: %s",
                             remoteMessage.getMessageId(),
                             (System.currentTimeMillis() - remoteMessage.getSentTime()),
                             SignalStore.misc().getLastKnownServerTimeOffset(),
                             remoteMessage.getPriority(),
                             remoteMessage.getOriginalPriority(),
                             NetworkUtil.getNetworkStatus(this)));

    if ("chat_message".equals(remoteMessage.getData().get("type"))) {
      showSixPinMessageNotification(remoteMessage);
      return;
    }

    String registrationChallenge   = remoteMessage.getData().get("challenge");
    String rateLimitChallenge      = remoteMessage.getData().get("rateLimitChallenge");
    String verificationCodeRequest = remoteMessage.getData().get("verificationCodeRequested");

    if (registrationChallenge != null) {
      handleRegistrationPushChallenge(registrationChallenge);
    } else if (rateLimitChallenge != null) {
      handleRateLimitPushChallenge(rateLimitChallenge);
    } else if (verificationCodeRequest != null && SignalStore.account().isPrimaryDevice()) {
      handleVerificationCodeRequested(verificationCodeRequest, remoteMessage.getSentTime());
    } else {
      handleReceivedNotification(AppDependencies.getApplication(), remoteMessage);
    }
  }

  @Override
  public void onDeletedMessages() {
    Log.w(TAG, "onDeleteMessages() -- Messages may have been dropped. Doing a normal message fetch.");
    handleReceivedNotification(AppDependencies.getApplication(), null);
  }

  @Override
  public void onNewToken(String token) {
    Log.i(TAG, "onNewToken()");
    SupabasePushRegistration.registerToken(this, token);

    if (!SignalStore.account().isRegistered()) {
      Log.i(TAG, "Got a new FCM token, but the user isn't registered.");
      return;
    }

    AppDependencies.getJobManager().add(new FcmRefreshJob());
  }

  @Override
  public void onMessageSent(@NonNull String s) {
    Log.i(TAG, "onMessageSent()" + s);
  }

  @Override
  public void onSendError(@NonNull String s, @NonNull Exception e) {
    Log.w(TAG, "onSendError()", e);
  }

  private void showSixPinMessageNotification(@NonNull RemoteMessage remoteMessage) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
          manager.createNotificationChannel(
            new NotificationChannel(
              "sixpin_messages",
              "6PIN messages",
              NotificationManager.IMPORTANCE_HIGH
            )
          );
        }
      }

      String messageId = remoteMessage.getData().get("message_id");
      Intent openIntent = new Intent(this, SupabaseAuthActivity.class)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
      openIntent.putExtra("sixpin.conversation_id", remoteMessage.getData().get("conversation_id"));
      openIntent.putExtra("sixpin.message_id", messageId);

      PendingIntent pendingIntent = PendingIntent.getActivity(
        this,
        messageId != null ? messageId.hashCode() : 0,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
      );

      String title = remoteMessage.getNotification() != null &&
        remoteMessage.getNotification().getTitle() != null
          ? remoteMessage.getNotification().getTitle()
          : "6PIN";
      NotificationCompat.Builder notification = new NotificationCompat.Builder(this, "sixpin_messages")
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText("New message")
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(pendingIntent);

      NotificationManagerCompat.from(this).notify(
        messageId != null ? messageId.hashCode() : (int) System.currentTimeMillis(),
        notification.build()
      );
    } catch (SecurityException error) {
      Log.w(TAG, "Notification permission is unavailable for 6PIN messages.");
    } catch (Exception error) {
      Log.w(TAG, "Could not display a 6PIN message notification.", error);
    }
  }

  private static void handleReceivedNotification(Context context, @Nullable RemoteMessage remoteMessage) {
    boolean highPriority = remoteMessage != null && remoteMessage.getPriority() == RemoteMessage.PRIORITY_HIGH;
    try {
      Log.d(TAG, String.format(Locale.US, "[handleReceivedNotification] API: %s, RemoteMessagePriority: %s", Build.VERSION.SDK_INT, remoteMessage != null ? remoteMessage.getPriority() : "n/a"));

      if (highPriority) {
        FcmFetchManager.startForegroundService(context);
      } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        FcmFetchManager.startBackgroundService(context);
      }
    } catch (Exception e) {
      Log.w(TAG, "Failed to start service.", e);
      SignalLocalMetrics.FcmServiceStartFailure.onFcmFailedToStart();
    }

    FcmFetchManager.enqueueFetch(context, highPriority);
  }

  private static void handleRegistrationPushChallenge(@NonNull String challenge) {
    Log.d(TAG, "Got a registration push challenge.");
    PushChallengeRequest.postChallengeResponse(challenge);
  }

  private static void handleRateLimitPushChallenge(@NonNull String challenge) {
    Log.d(TAG, "Got a rate limit push challenge.");
    AppDependencies.getJobManager().add(new SubmitRateLimitPushChallengeJob(challenge));
  }

  private static void handleVerificationCodeRequested(String verificationCodeRequestJson, long sentTime) {
    Log.i(TAG, "Got a verification code requested push.");

    VerificationCodeRequestedPush verificationRequestedPush = VerificationCodeRequestedPush.fromJson(verificationCodeRequestJson);

    long requestedAt;
    if (verificationRequestedPush != null && verificationRequestedPush.getTimestamp() != null) {
      requestedAt = verificationRequestedPush.getTimestamp();
    } else {
      Log.w(TAG, "Unable to parse requested at timestamp from server, using sent time instead");
      requestedAt = sentTime;
    }

    SignalStore.account().setVerificationCodeRequestedAtMs(requestedAt);
  }
}