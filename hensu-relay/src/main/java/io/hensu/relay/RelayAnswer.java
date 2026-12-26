package io.hensu.relay;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/// What the Hensu server answered to each relay request, typed so a caller handles every
/// case of the protocol with an exhaustive `switch`.
///
/// Each request has its own answer type; the {@link Refusal}s are shared by all four,
/// because any relay request may be refused for the same reasons.
///
/// - `publish` – {@link Published}, {@link Collision}, {@link CatalogTooLarge}
/// - `poll` – {@link Work}, {@link Stale}
/// - `ack` – {@link Started}, {@link NotOffered}
/// - `complete` – {@link Recorded}, {@link AlreadySettled}, {@link UnknownCall},
///   {@link CompletionTooLarge}
/// - any request – {@link RateLimited}, {@link Upgrade}, {@link Unauthorized},
///   {@link Unreachable}, {@link Rejected}
public final class RelayAnswer {

    private RelayAnswer() {}

    /// The answer to a catalog publish.
    ///
    /// ### Permitted Subtypes
    /// - {@link Published} – the version is held and live
    /// - {@link Collision} – another relay of the tenant publishes some of its names
    /// - {@link CatalogTooLarge} – past the server's size caps
    /// - {@link Refusal} – refused for a reason any request may be
    public sealed interface Publish permits Published, Collision, CatalogTooLarge, Refusal {}

    /// The answer to a poll.
    ///
    /// ### Permitted Subtypes
    /// - {@link Work} – offers and cancellations, possibly both empty
    /// - {@link Stale} – the polled catalog version is not live; publish it
    /// - {@link Refusal} – refused for a reason any request may be
    public sealed interface Poll permits Work, Stale, Refusal {}

    /// The answer to an acknowledgement.
    ///
    /// ### Permitted Subtypes
    /// - {@link Started} – execute the call within the budget
    /// - {@link NotOffered} – not a current offer; do not execute it
    /// - {@link Refusal} – refused for a reason any request may be
    public sealed interface Ack permits Started, NotOffered, Refusal {}

    /// The answer to a completion.
    ///
    /// ### Permitted Subtypes
    /// - {@link Recorded} – the outcome is recorded
    /// - {@link AlreadySettled} – the call settled before, at its deadline or by an
    ///   earlier completion; this outcome was not recorded
    /// - {@link UnknownCall} – no started call of this relay carries the token
    /// - {@link CompletionTooLarge} – the body is larger than the server records
    /// - {@link Refusal} – refused for a reason any request may be
    public sealed interface Complete
            permits Recorded, AlreadySettled, UnknownCall, CompletionTooLarge, Refusal {}

    /// A refusal any relay request may receive.
    ///
    /// ### Permitted Subtypes
    /// - {@link RateLimited} – `429`; wait at least `Retry-After`
    /// - {@link Upgrade} – `426`; the server no longer serves this relay's version
    /// - {@link Unauthorized} – `401` or `403`; the relay token was refused
    /// - {@link Unreachable} – no node answered, or one answered `5xx`; retry
    /// - {@link Rejected} – any other answer, which the protocol does not expect
    public sealed interface Refusal extends Publish, Poll, Ack, Complete
            permits RateLimited, Upgrade, Unauthorized, Unreachable, Rejected {}

    /// `204` to a publish.
    public record Published() implements Publish {}

    /// `409` to a publish.
    ///
    /// @param names the tool names another relay's live version publishes, not null
    public record Collision(List<String> names) implements Publish {

        /// Copies the names.
        ///
        /// @throws NullPointerException if names is null
        public Collision {
            names = List.copyOf(names);
        }
    }

    /// `413` to a publish.
    ///
    /// @param maxTools the most tools one version may publish
    /// @param maxBytes the most UTF-8 bytes its descriptors may take
    public record CatalogTooLarge(int maxTools, int maxBytes) implements Publish {}

    /// `200` to a poll.
    ///
    /// @param tasks the offers, never null
    /// @param cancel the held offer tokens the server no longer wants run, never null
    public record Work(List<Task> tasks, List<String> cancel) implements Poll {

        /// Copies the lists.
        ///
        /// @throws NullPointerException if either list is null
        public Work {
            tasks = List.copyOf(tasks);
            cancel = List.copyOf(cancel);
        }
    }

    /// `409` to a poll.
    public record Stale() implements Poll {}

    /// `204` to an acknowledgement.
    ///
    /// @param budgetMillis how long until the call deadline, by the server's database
    ///     clock, as `Hensu-Call-Budget-Ms` stated it
    public record Started(long budgetMillis) implements Ack {}

    /// `409` to an acknowledgement.
    public record NotOffered() implements Ack {}

    /// `204` to a completion.
    public record Recorded() implements Complete {}

    /// `409` to a completion.
    public record AlreadySettled() implements Complete {}

    /// `404` to a completion.
    public record UnknownCall() implements Complete {}

    /// `413` to a completion.
    ///
    /// @param maxBytes the largest completion body the server records
    public record CompletionTooLarge(int maxBytes) implements Complete {}

    /// `429` to any request.
    ///
    /// @param retryAfter how long to wait at least, never null
    public record RateLimited(Duration retryAfter) implements Refusal {

        /// Validates the wait.
        ///
        /// @throws NullPointerException if retryAfter is null
        public RateLimited {
            Objects.requireNonNull(retryAfter, "retryAfter must not be null");
        }
    }

    /// `426` to any request.
    ///
    /// @param oldestSupported the oldest relay version the server serves, as it named it,
    ///     not null
    public record Upgrade(String oldestSupported) implements Refusal {}

    /// `401` or `403` to any request.
    ///
    /// @param status the HTTP status
    public record Unauthorized(int status) implements Refusal {}

    /// No answer, or a `5xx`.
    ///
    /// @param reason what happened, for a log line, not null
    public record Unreachable(String reason) implements Refusal {}

    /// An answer the protocol does not define for this request.
    ///
    /// @param status the HTTP status
    /// @param detail an excerpt of the body with its line breaks removed, for a log line,
    ///     not null
    public record Rejected(int status, String detail) implements Refusal {}
}
