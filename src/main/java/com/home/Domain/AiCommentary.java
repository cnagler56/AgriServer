package com.home.Domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * A generated AI report recap, keyed by the same cache key CropCommentaryService
 * uses in memory (commodity/year/report period). Persisted so a restart — or a
 * Railway sleep/wake cold start — serves the stored recap instead of paying for
 * a fresh Claude call.
 */
@Entity
@Table(name = "ai_commentary",
       uniqueConstraints = @UniqueConstraint(columnNames = {"cache_key"}))
public class AiCommentary {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(nullable = false)
	private String cacheKey;

	@Lob
	@Column(columnDefinition = "TEXT")
	private String commentary;

	private String model;

	private LocalDateTime generatedAt;

	public Long getId() { return id; }
	public void setId(Long id) { this.id = id; }

	public String getCacheKey() { return cacheKey; }
	public void setCacheKey(String cacheKey) { this.cacheKey = cacheKey; }

	public String getCommentary() { return commentary; }
	public void setCommentary(String commentary) { this.commentary = commentary; }

	public String getModel() { return model; }
	public void setModel(String model) { this.model = model; }

	public LocalDateTime getGeneratedAt() { return generatedAt; }
	public void setGeneratedAt(LocalDateTime generatedAt) { this.generatedAt = generatedAt; }
}
