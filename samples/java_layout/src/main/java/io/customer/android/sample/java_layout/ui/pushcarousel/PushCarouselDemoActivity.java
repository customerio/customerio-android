package io.customer.android.sample.java_layout.ui.pushcarousel;

import android.content.Context;
import android.os.Bundle;

import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.customer.android.sample.java_layout.databinding.ActivityPushCarouselDemoBinding;
import io.customer.android.sample.java_layout.ui.core.BaseActivity;
import io.customer.messagingpush.CustomerIOFirebaseMessagingService;

/**
 * Sends hand-written push carousels through the SDK's real FCM entry point, with no backend involved.
 */
public class PushCarouselDemoActivity extends BaseActivity<ActivityPushCarouselDemoBinding> {

    private static final String CARD_1_IMAGE = image("4F46E5", "Card+1");
    private static final String BROKEN_IMAGE = "https://placehold.co/this-image-does-not-exist.png";

    // The SDK downloads a carousel's images while it handles the push, so pushes are sent off the main thread.
    private final ExecutorService pushes = Executors.newSingleThreadExecutor();

    @Override
    protected ActivityPushCarouselDemoBinding inflateViewBinding() {
        return ActivityPushCarouselDemoBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void setupContent() {
        binding.topAppBar.setNavigationOnClickListener(v -> finish());
        binding.sendCarouselButton.setOnClickListener(v -> send(
                card("shoes", CARD_1_IMAGE, "Summer sneakers", "Opens Settings", "java-sample://settings"),
                card("jackets", image("059669", "Card+2"), "Rain jackets", "Opens Login", "java-sample://login"),
                card("bags", image("DC2626", "Card+3"), "Weekend bags", "No link of its own, so it opens the message's", null)
        ));
        // Large photos and a white card, to check memory on small devices and the arrows on a light image.
        binding.sendLargeCarouselButton.setOnClickListener(v -> send(
                card("forest", "https://picsum.photos/id/10/4000/2000.jpg", "Forest", "4000 x 2000 photo", null),
                card("white", "https://placehold.co/4000x2000/FFFFFF/000000/png?text=White+card", "White card", "Arrows on a light image", null),
                card("river", "https://picsum.photos/id/1015/4000/2000.jpg", "River", "4000 x 2000 photo", null),
                card("dog", "https://picsum.photos/id/1025/4000/2000.jpg", "Dog", "4000 x 2000 photo", null),
                card("coast", "https://picsum.photos/id/1043/4000/2000.jpg", "Coast", "4000 x 2000 photo", null)
        ));
        // A carousel needs two cards to move between, so with one the SDK shows the ordinary rich push instead.
        binding.sendInvalidCarouselButton.setOnClickListener(v -> send(
                card("shoes", CARD_1_IMAGE, "Summer sneakers", null, "java-sample://settings")
        ));
        // The SDK leaves out a card whose image fails while two cards remain.
        binding.sendCarouselWithBrokenCardButton.setOnClickListener(v -> send(
                card("shoes", CARD_1_IMAGE, "Summer sneakers", null, "java-sample://settings"),
                card("missing", BROKEN_IMAGE, "Missing image", null, null),
                card("bags", image("DC2626", "Card+3"), "Weekend bags", null, null)
        ));
        // With one card left, the SDK shows the ordinary rich push instead.
        binding.sendBrokenImageCarouselButton.setOnClickListener(v -> send(
                card("shoes", CARD_1_IMAGE, "Summer sneakers", null, "java-sample://settings"),
                card("missing", BROKEN_IMAGE, "Missing image", null, null)
        ));
    }

    @Override
    protected void onDestroy() {
        pushes.shutdown();
        super.onDestroy();
    }

    private void send(JSONObject... cards) {
        Bundle data = new Bundle();
        data.putString("CIO-Delivery-ID", "push-carousel-demo-" + UUID.randomUUID());
        data.putString("CIO-Delivery-Token", "push-carousel-demo-token");
        data.putString("title", "This week's picks");
        data.putString("body", "Expand to browse them");
        data.putString("image", CARD_1_IMAGE);
        data.putString("link", "java-sample://dashboard");
        data.putString("cio_carousel", carousel(cards).toString());
        Context context = getApplicationContext();
        pushes.execute(() -> CustomerIOFirebaseMessagingService.onMessageReceived(context, new RemoteMessage(data)));
    }

    private static String image(String color, String text) {
        return "https://placehold.co/1024x512/" + color + "/FFFFFF/png?text=" + text;
    }

    private static JSONObject carousel(JSONObject... cards) {
        try {
            JSONArray array = new JSONArray();
            for (JSONObject card : cards) array.put(card);
            return new JSONObject().put("v", 1).put("cards", array);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject card(String id, String image, String title, String subtitle, String link) {
        try {
            return new JSONObject()
                    .put("id", id)
                    .put("image", image)
                    .put("title", title)
                    .putOpt("subtitle", subtitle)
                    .putOpt("link", link);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
