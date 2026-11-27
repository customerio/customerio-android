package io.customer.android.sample.java_layout.ui.pushstory;

import android.content.Context;
import android.os.Bundle;

import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.customer.android.sample.java_layout.databinding.ActivityPushStoryDemoBinding;
import io.customer.android.sample.java_layout.ui.core.BaseActivity;
import io.customer.messagingpush.CustomerIOFirebaseMessagingService;

/**
 * Sends hand-written push stories through the SDK's real FCM entry point, with no backend involved.
 */
public class PushStoryDemoActivity extends BaseActivity<ActivityPushStoryDemoBinding> {

    private static final String PAGE_1_IMAGE = image("4F46E5", "Page+1");
    private static final String BROKEN_IMAGE = "https://placehold.co/this-image-does-not-exist.png";

    // The SDK downloads a story's images while it handles the push, so pushes are sent off the main thread.
    private final ExecutorService pushes = Executors.newSingleThreadExecutor();

    @Override
    protected ActivityPushStoryDemoBinding inflateViewBinding() {
        return ActivityPushStoryDemoBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void setupContent() {
        binding.topAppBar.setNavigationOnClickListener(v -> finish());
        binding.sendStoryButton.setOnClickListener(v -> send(
                page("shoes", PAGE_1_IMAGE, "Summer sneakers", "Opens Settings", "java-sample://settings"),
                page("jackets", image("059669", "Page+2"), "Rain jackets", "Opens Login", "java-sample://login"),
                page("bags", image("DC2626", "Page+3"), "Weekend bags", "No link of its own, so it opens the message's", null)
        ));
        // Large photos and a white page, to check memory on small devices and the arrows on a light image.
        binding.sendLargeStoryButton.setOnClickListener(v -> send(
                page("forest", "https://picsum.photos/id/10/4000/2000.jpg", "Forest", "4000 x 2000 photo", null),
                page("white", "https://placehold.co/4000x2000/FFFFFF/000000/png?text=White+page", "White page", "Arrows on a light image", null),
                page("river", "https://picsum.photos/id/1015/4000/2000.jpg", "River", "4000 x 2000 photo", null),
                page("dog", "https://picsum.photos/id/1025/4000/2000.jpg", "Dog", "4000 x 2000 photo", null),
                page("coast", "https://picsum.photos/id/1043/4000/2000.jpg", "Coast", "4000 x 2000 photo", null)
        ));
        // One page breaks the contract, so the SDK shows the ordinary rich push instead.
        binding.sendInvalidStoryButton.setOnClickListener(v -> send(
                page("shoes", PAGE_1_IMAGE, "Summer sneakers", null, "java-sample://settings")
        ));
        // The SDK leaves out a page whose image fails while two pages remain.
        binding.sendStoryWithBrokenPageButton.setOnClickListener(v -> send(
                page("shoes", PAGE_1_IMAGE, "Summer sneakers", null, "java-sample://settings"),
                page("missing", BROKEN_IMAGE, "Missing image", null, null),
                page("bags", image("DC2626", "Page+3"), "Weekend bags", null, null)
        ));
        // With one page left, the SDK shows the ordinary rich push instead.
        binding.sendBrokenImageStoryButton.setOnClickListener(v -> send(
                page("shoes", PAGE_1_IMAGE, "Summer sneakers", null, "java-sample://settings"),
                page("missing", BROKEN_IMAGE, "Missing image", null, null)
        ));
    }

    @Override
    protected void onDestroy() {
        pushes.shutdown();
        super.onDestroy();
    }

    private void send(JSONObject... pages) {
        Bundle data = new Bundle();
        data.putString("CIO-Delivery-ID", "push-story-demo-" + UUID.randomUUID());
        data.putString("CIO-Delivery-Token", "push-story-demo-token");
        data.putString("title", "This week's picks");
        data.putString("body", "Expand to browse them");
        data.putString("image", PAGE_1_IMAGE);
        data.putString("link", "java-sample://dashboard");
        data.putString("cio_story", story(pages).toString());
        Context context = getApplicationContext();
        pushes.execute(() -> CustomerIOFirebaseMessagingService.onMessageReceived(context, new RemoteMessage(data)));
    }

    private static String image(String color, String text) {
        return "https://placehold.co/1024x512/" + color + "/FFFFFF/png?text=" + text;
    }

    private static JSONObject story(JSONObject... pages) {
        try {
            JSONArray array = new JSONArray();
            for (JSONObject page : pages) array.put(page);
            return new JSONObject().put("v", 1).put("pages", array);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject page(String id, String image, String title, String subtitle, String link) {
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
