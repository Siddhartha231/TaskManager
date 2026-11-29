package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

record TaskEntry(UUID accountId, UUID id, String title, String description, LocalDate dueDate,
                 Priority priority, Recurrence recurrence, boolean done, LocalDateTime createdAt,
                 Instant updatedAt, Instant deletedAt, long version) { }
