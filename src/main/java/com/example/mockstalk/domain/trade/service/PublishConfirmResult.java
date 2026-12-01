package com.example.mockstalk.domain.trade.service;

/**
 * Outcome of one Rabbit publish attempt with publisher confirm wait.
 * Timeout and NACK are both fail-closed (do not advance Redis change-gate).
 */
public enum PublishConfirmResult {
	ACK,
	NACK,
	TIMEOUT,
	SEND_FAILED
}
