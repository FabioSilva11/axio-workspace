package com.saaspaymentsolutions.axion;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.saaspaymentsolutions.axion.port.BuiltInGeminiConfig;
import com.saaspaymentsolutions.axion.port.VoidPortRefreshModelService;
import com.saaspaymentsolutions.axion.port.VoidPortSettings;

/** Seletor simplificado de modelos Gemini. */
public final class KelivoModelBottomSheet {

    public interface Callback {
        void onModelSelected(String providerId, String modelId);
    }

    private static final String PREF_PINNED = "pinned_models_v1";
    private static final String PREF_PINNED_LEGACY = "kelivo_pinned_models";

    private KelivoModelBottomSheet() {
    }

    public static void show(@NonNull ChatActivity activity, @NonNull Callback callback) {
        SharedPreferences prefs = AiChatSettingsHelper.prefs(activity);

        BottomSheetDialog dialog = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_kelivo_model, null);
        dialog.setContentView(content);

        ImageView back = content.findViewById(R.id.model_back);
        TextView title = content.findViewById(R.id.model_sheet_title);
        EditText search = content.findViewById(R.id.model_search);
        ImageView favoritesJump = content.findViewById(R.id.model_favorites_jump);
        RecyclerView list = content.findViewById(R.id.model_list);
        LinearLayout legacyChips = content.findViewById(R.id.provider_chips);
        if (legacyChips != null) legacyChips.setVisibility(View.GONE);

        KelivoModelSheetAdapter adapter = new KelivoModelSheetAdapter();
        list.setLayoutManager(new LinearLayoutManager(activity));
        list.setAdapter(adapter);

        final VoidPortSettings.ProviderCardSpec geminiSpec = new VoidPortSettings.ProviderCardSpec(
                BuiltInGeminiConfig.PROVIDER_ID,
                BuiltInGeminiConfig.PROVIDER_LABEL,
                "",
                null,
                false);
        final java.util.concurrent.atomic.AtomicBoolean favoritesOnly =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        Runnable render = () -> {
            String query = search.getText() == null
                    ? ""
                    : search.getText().toString().trim().toLowerCase(Locale.getDefault());
            back.setVisibility(View.GONE);
            title.setText(R.string.axion_choose_model);
            search.setHint(R.string.axion_search_models);
            favoritesJump.setVisibility(hasPinnedForProvider(activity, BuiltInGeminiConfig.PROVIDER_ID)
                    ? View.VISIBLE : View.GONE);
            adapter.submit(buildModelRows(activity, geminiSpec, query, prefs, favoritesOnly.get()));
        };

        adapter.setListener(new KelivoModelSheetAdapter.Listener() {
            @Override
            public void onProviderSelected(String pid) {
                render.run();
            }

            @Override
            public void onModelSelected(String pid, String modelId) {
                prefs.edit()
                        .putString(AiChatSettingsHelper.PREF_CURRENT_PROVIDER, BuiltInGeminiConfig.PROVIDER_ID)
                        .putString(AiChatSettingsHelper.PREF_CURRENT_MODEL, modelId)
                        .apply();
                callback.onModelSelected(BuiltInGeminiConfig.PROVIDER_ID, modelId);
                dialog.dismiss();
            }

            @Override
            public void onFavoriteToggle(String pid, String modelId) {
                togglePinned(activity, BuiltInGeminiConfig.PROVIDER_ID, modelId);
                render.run();
            }
        });

        favoritesJump.setOnClickListener(v -> {
            favoritesOnly.set(!favoritesOnly.get());
            favoritesJump.setAlpha(favoritesOnly.get() ? 1.0f : 0.65f);
            render.run();
            list.scrollToPosition(0);
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { render.run(); }
            @Override public void afterTextChanged(Editable s) { }
        });

        dialog.setOnShowListener(d -> {
            View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
                int targetHeight = (int) (metrics.heightPixels * 0.82f);
                sheet.getLayoutParams().height = targetHeight;
                BottomSheetBehavior<View> behavior = BottomSheetBehavior.from(sheet);
                behavior.setPeekHeight(targetHeight);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            }
        });

        render.run();
        dialog.show();
        VoidPortRefreshModelService.refreshProviderAsync(activity, BuiltInGeminiConfig.PROVIDER_ID, true, result -> {
            if (!activity.isFinishing() && !activity.isDestroyed() && dialog.isShowing()
                    && result != null
                    && result.state == VoidPortRefreshModelService.RefreshState.FINISHED) {
                render.run();
            }
        });
    }

    private static List<KelivoModelSheetAdapter.Row> buildModelRows(
            Context context,
            VoidPortSettings.ProviderCardSpec provider,
            String query,
            SharedPreferences prefs,
            boolean favoritesOnly) {
        List<KelivoModelSheetAdapter.Row> rows = new ArrayList<>();
        Set<String> pinned = getPinned(context);
        String currentProvider = prefs.getString(AiChatSettingsHelper.PREF_CURRENT_PROVIDER, "");
        String currentModel = prefs.getString(AiChatSettingsHelper.PREF_CURRENT_MODEL, "");

        for (VoidPortSettings.ModelOption option : VoidPortSettings.getVisibleModelOptions(prefs)) {
            if (!provider.providerId.equals(option.providerId)) continue;
            if (!matches(option.model, option.model, query)) continue;
            boolean modelPinned = pinned.contains(pinnedKey(option.providerId, option.model));
            if (favoritesOnly && !modelPinned) continue;
            boolean selected = option.providerId.equals(currentProvider)
                    && option.model.equals(currentModel);
            rows.add(new KelivoModelSheetAdapter.Row(
                    option.providerId, option.providerLabel, option.model, selected, modelPinned));
        }

        if (rows.isEmpty()) {
            rows.add(KelivoModelSheetAdapter.Row.empty(
                    context.getString(R.string.axion_no_models_in_provider)));
        }
        return rows;
    }

    private static boolean matches(String name, String id, String query) {
        if (query == null || query.isEmpty()) return true;
        String normalized = query.toLowerCase(Locale.getDefault());
        return (name != null && name.toLowerCase(Locale.getDefault()).contains(normalized))
                || (id != null && id.toLowerCase(Locale.getDefault()).contains(normalized));
    }

    private static boolean hasPinnedForProvider(Context context, String providerId) {
        String prefix = (providerId == null ? "" : providerId) + "::";
        for (String item : getPinned(context)) {
            if (item.startsWith(prefix)) return true;
        }
        return false;
    }

    private static Set<String> getPinned(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("chat_settings", Context.MODE_PRIVATE);
        Set<String> pinned = new HashSet<>(prefs.getStringSet(PREF_PINNED, new HashSet<>()));
        pinned.addAll(prefs.getStringSet(PREF_PINNED_LEGACY, new HashSet<>()));
        return pinned;
    }

    private static void togglePinned(Context context, String providerId, String modelId) {
        SharedPreferences prefs = context.getSharedPreferences("chat_settings", Context.MODE_PRIVATE);
        Set<String> pinned = new HashSet<>(prefs.getStringSet(PREF_PINNED, new HashSet<>()));
        Set<String> legacyPinned = new HashSet<>(prefs.getStringSet(PREF_PINNED_LEGACY, new HashSet<>()));
        pinned.addAll(legacyPinned);
        String key = pinnedKey(providerId, modelId);
        if (pinned.contains(key)) {
            pinned.remove(key);
            legacyPinned.remove(key);
        } else {
            pinned.add(key);
        }
        prefs.edit()
                .putStringSet(PREF_PINNED, pinned)
                .putStringSet(PREF_PINNED_LEGACY, legacyPinned)
                .apply();
    }

    private static String pinnedKey(String providerId, String modelId) {
        return (providerId == null ? "" : providerId) + "::" + (modelId == null ? "" : modelId);
    }
}
