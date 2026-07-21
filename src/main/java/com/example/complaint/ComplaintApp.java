package com.example.complaint;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-file Online Complaint Management System.
 *
 * Requires Spring Boot 3.x with spring-boot-starter-web and
 * spring-boot-starter-validation.  A demonstration administrator is seeded:
 * username {@code admin}, password {@code Admin@123}. Change this before use.
 */
@SpringBootApplication
@RestController
public class ComplaintApp {
    public static void main(String[] args) {
        SpringApplication.run(ComplaintApp.class, args);
    }

    private final Map<String, User> users = new ConcurrentHashMap<>();
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final Map<Long, Complaint> complaints = new ConcurrentHashMap<>();
    private final AtomicLong complaintIds = new AtomicLong();

    public ComplaintApp() {
        users.put("admin", new User("admin", "Admin@123", Role.ADMIN));
    }

    @GetMapping("/")
    public Map<String, Object> home() {
        return Map.of(
                "application", "Online Complaint Management System",
                "status", "running",
                "endpoints", List.of(
                        "POST /api/auth/register",
                        "POST /api/auth/login",
                        "POST /api/complaints",
                        "GET /api/complaints",
                        "GET /api/complaints/{id}",
                        "POST /api/complaints/{id}/comments",
                        "GET /api/admin/complaints",
                        "PUT /api/admin/complaints/{id}/assignee",
                        "PATCH /api/admin/complaints/{id}/status"));
    }

    // ---------- Authentication ----------

    @PostMapping("/api/auth/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        String username = request.username().trim().toLowerCase(Locale.ROOT);
        if (users.putIfAbsent(username, new User(username, request.password(), Role.USER)) != null) {
            throw new ApiException(HttpStatus.CONFLICT, "Username is already registered");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(issueToken(users.get(username)));
    }

    @PostMapping("/api/auth/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        User user = users.get(request.username().trim().toLowerCase(Locale.ROOT));
        if (user == null || !user.password.equals(request.password())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
        }
        return issueToken(user);
    }

    // ---------- User complaint endpoints ----------

    @PostMapping("/api/complaints")
    public ResponseEntity<Complaint> createComplaint(
            @RequestHeader(value = "X-Auth", required = false) String token,
            @Valid @RequestBody CreateComplaintRequest request) {
        User user = authenticated(token);
        long id = complaintIds.incrementAndGet();
        Instant now = Instant.now();
        Complaint complaint = new Complaint(id, request.title().trim(), request.description().trim(),
                request.category(), request.priority(), Status.OPEN, user.username, null, now, now);
        complaints.put(id, complaint);
        return ResponseEntity.status(HttpStatus.CREATED).body(complaint);
    }

    @GetMapping("/api/complaints")
    public List<Complaint> myComplaints(@RequestHeader(value = "X-Auth", required = false) String token) {
        User user = authenticated(token);
        return complaints.values().stream()
                .filter(c -> c.createdBy.equals(user.username))
                .sorted((left, right) -> right.getCreatedAt().compareTo(left.getCreatedAt()))
                .toList();
    }

    @GetMapping("/api/complaints/{id}")
    public Complaint getComplaint(@RequestHeader(value = "X-Auth", required = false) String token,
                                  @PathVariable long id) {
        User user = authenticated(token);
        Complaint complaint = complaint(id);
        if (user.role != Role.ADMIN && !complaint.createdBy.equals(user.username)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "You may only access your own complaints");
        }
        return complaint;
    }

    @PostMapping("/api/complaints/{id}/comments")
    public ResponseEntity<Comment> addComment(@RequestHeader(value = "X-Auth", required = false) String token,
                                              @PathVariable long id,
                                              @Valid @RequestBody CommentRequest request) {
        User user = authenticated(token);
        Complaint complaint = complaint(id);
        if (user.role != Role.ADMIN && !complaint.createdBy.equals(user.username)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "You may only comment on your own complaints");
        }
        Comment comment = complaint.addComment(user.username, request.message().trim());
        return ResponseEntity.status(HttpStatus.CREATED).body(comment);
    }

    // ---------- Administrator endpoints ----------

    @GetMapping("/api/admin/complaints")
    public List<Complaint> searchComplaints(@RequestHeader(value = "X-Auth", required = false) String token,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) Category category,
                                             @RequestParam(required = false) Priority priority,
                                             @RequestParam(required = false) String assignedAdmin,
                                             @RequestParam(required = false) String q) {
        requireAdmin(token);
        Status requestedStatus = status == null ? null : Status.from(status);
        return complaints.values().stream().filter(c -> requestedStatus == null || c.status == requestedStatus)
                .filter(c -> category == null || c.category == category)
                .filter(c -> priority == null || c.priority == priority)
                .filter(c -> assignedAdmin == null || Objects.equals(c.assignedAdmin, assignedAdmin.trim().toLowerCase(Locale.ROOT)))
                .filter(c -> q == null || containsIgnoreCase(c.title, q) || containsIgnoreCase(c.description, q))
                .sorted((left, right) -> right.getUpdatedAt().compareTo(left.getUpdatedAt())).toList();
    }

    @PutMapping("/api/admin/complaints/{id}/assignee")
    public Complaint assignAdmin(@RequestHeader(value = "X-Auth", required = false) String token,
                                 @PathVariable long id, @Valid @RequestBody AssignRequest request) {
        requireAdmin(token);
        String username = request.adminUsername().trim().toLowerCase(Locale.ROOT);
        User assignee = users.get(username);
        if (assignee == null || assignee.role != Role.ADMIN) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "adminUsername must identify a registered administrator");
        }
        Complaint complaint = complaint(id);
        complaint.assign(username);
        return complaint;
    }

    @PatchMapping("/api/admin/complaints/{id}/status")
    public Complaint changeStatus(@RequestHeader(value = "X-Auth", required = false) String token,
                                  @PathVariable long id, @Valid @RequestBody StatusRequest request) {
        requireAdmin(token);
        Complaint complaint = complaint(id);
        complaint.changeStatus(request.status());
        return complaint;
    }

    private AuthResponse issueToken(User user) {
        String token = UUID.randomUUID().toString();
        tokens.put(token, user.username);
        return new AuthResponse(token, user.username, user.role);
    }

    private User authenticated(String token) {
        String username = token == null ? null : tokens.get(token.trim());
        User user = username == null ? null : users.get(username);
        if (user == null) throw new ApiException(HttpStatus.UNAUTHORIZED, "A valid X-Auth token is required");
        return user;
    }

    private User requireAdmin(String token) {
        User user = authenticated(token);
        if (user.role != Role.ADMIN) throw new ApiException(HttpStatus.FORBIDDEN, "Administrator access is required");
        return user;
    }

    private Complaint complaint(long id) {
        Complaint complaint = complaints.get(id);
        if (complaint == null) throw new ApiException(HttpStatus.NOT_FOUND, "Complaint " + id + " was not found");
        return complaint;
    }

    private static boolean containsIgnoreCase(String text, String search) {
        return text.toLowerCase(Locale.ROOT).contains(search.trim().toLowerCase(Locale.ROOT));
    }

    public enum Role { USER, ADMIN }
    public enum Category { BILLING, SERVICE, TECHNICAL, PRODUCT, OTHER }
    public enum Priority { LOW, MEDIUM, HIGH, CRITICAL }

    public enum Status {
        OPEN("Open"), IN_PROGRESS("In progress"), RESOLVED("Resolved"), CLOSED("Closed");
        private final String value;
        Status(String value) { this.value = value; }
        @JsonValue public String value() { return value; }
        @JsonCreator public static Status from(String value) {
            return Arrays.stream(values()).filter(v -> v.name().equalsIgnoreCase(value) || v.value.equalsIgnoreCase(value))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Invalid status: " + value));
        }
    }

    public record RegisterRequest(@NotBlank @Size(min = 3, max = 50) String username,
                                  @NotBlank @Size(min = 8, max = 100) String password) { }
    public record LoginRequest(@NotBlank String username, @NotBlank String password) { }
    public record CreateComplaintRequest(@NotBlank @Size(max = 140) String title,
                                         @NotBlank @Size(max = 5000) String description,
                                         @NotNull Category category, @NotNull Priority priority) { }
    public record CommentRequest(@NotBlank @Size(max = 2000) String message) { }
    public record AssignRequest(@NotBlank @Size(max = 50) String adminUsername) { }
    public record StatusRequest(@NotNull Status status) { }
    public record AuthResponse(String token, String username, Role role) { }

    private static final class User {
        final String username; final String password; final Role role;
        User(String username, String password, Role role) { this.username = username; this.password = password; this.role = role; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class Complaint {
        private final long id; private final String title; private final String description;
        private final Category category; private final Priority priority; private Status status;
        private final String createdBy; private String assignedAdmin; private final Instant createdAt; private Instant updatedAt;
        private final List<Comment> comments = new ArrayList<>();
        Complaint(long id, String title, String description, Category category, Priority priority, Status status,
                  String createdBy, String assignedAdmin, Instant createdAt, Instant updatedAt) {
            this.id = id; this.title = title; this.description = description; this.category = category; this.priority = priority;
            this.status = status; this.createdBy = createdBy; this.assignedAdmin = assignedAdmin;
            this.createdAt = createdAt; this.updatedAt = updatedAt;
        }
        public long getId() { return id; } public String getTitle() { return title; } public String getDescription() { return description; }
        public Category getCategory() { return category; } public Priority getPriority() { return priority; } public synchronized Status getStatus() { return status; }
        public String getCreatedBy() { return createdBy; } public synchronized String getAssignedAdmin() { return assignedAdmin; }
        public Instant getCreatedAt() { return createdAt; } public synchronized Instant getUpdatedAt() { return updatedAt; }
        public synchronized List<Comment> getComments() { return List.copyOf(comments); }
        synchronized Comment addComment(String author, String message) {
            Comment comment = new Comment(comments.size() + 1L, author, message, Instant.now());
            comments.add(comment); updatedAt = comment.createdAt(); return comment;
        }
        synchronized void assign(String adminUsername) { assignedAdmin = adminUsername; updatedAt = Instant.now(); }
        synchronized void changeStatus(Status newStatus) { status = newStatus; updatedAt = Instant.now(); }
    }

    public record Comment(long id, String author, String message, Instant createdAt) { }

    @RestControllerAdvice
    static class ApiErrors {
        @ExceptionHandler(ApiException.class)
        ResponseEntity<ErrorResponse> api(ApiException e) {
            return ResponseEntity.status(e.status.value())
                    .body(new ErrorResponse(e.status.value(), e.getMessage(), null, Instant.now()));
        }
        @ExceptionHandler(MethodArgumentNotValidException.class)
        ResponseEntity<ErrorResponse> validation(MethodArgumentNotValidException e) {
            Map<String, String> fields = new LinkedHashMap<>();
            for (FieldError fieldError : e.getBindingResult().getFieldErrors()) {
                fields.put(fieldError.getField(),
                        Objects.requireNonNullElse(fieldError.getDefaultMessage(), "Invalid value"));
            }
            return ResponseEntity.badRequest().body(new ErrorResponse(400, "Validation failed", fields, Instant.now()));
        }
        @ExceptionHandler({IllegalArgumentException.class})
        ResponseEntity<ErrorResponse> badRequest(IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(400, e.getMessage(), null, Instant.now()));
        }
        @ExceptionHandler(HttpMessageNotReadableException.class)
        ResponseEntity<ErrorResponse> unreadableBody(HttpMessageNotReadableException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    400, "Request body is malformed or contains an invalid enum value", null, Instant.now()));
        }
    }

    static class ApiException extends RuntimeException {
        final HttpStatus status;
        ApiException(HttpStatus status, String message) { super(message); this.status = status; }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorResponse(int status, String message, Map<String, String> fields, Instant timestamp) { }
}
