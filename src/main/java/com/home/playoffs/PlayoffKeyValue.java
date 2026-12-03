package com.home.playoffs;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Small values the game keeps for itself, such as its push-alert key pair. */
@Entity
@Table(name = "playoff_key_values")
public class PlayoffKeyValue {

    @Id
    @Column(length = 64)
    private String name;

    @Column(nullable = false, length = 1000)
    private String value;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }
}
