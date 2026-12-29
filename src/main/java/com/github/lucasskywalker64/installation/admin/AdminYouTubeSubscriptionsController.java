package com.github.lucasskywalker64.installation.admin;

import com.github.lucasskywalker64.youtube.YouTubeSubscriptions;
import com.github.lucasskywalker64.youtube.YouTubeSubscriptions.HealthSummary;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin/api/youtube/subscriptions")
class AdminYouTubeSubscriptionsController {

    private final YouTubeSubscriptions subscriptions;

    AdminYouTubeSubscriptionsController(YouTubeSubscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    @GetMapping
    HealthSummary health() {
        return subscriptions.health();
    }

    @PostMapping("/retry")
    HealthSummary retry() {
        return subscriptions.retryNow();
    }
}
