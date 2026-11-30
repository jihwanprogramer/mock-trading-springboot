package com.example.mockstalk.domain.trade.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import com.example.mockstalk.common.baseEntity.BaseEntity;
import com.example.mockstalk.domain.order.entity.Type;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Entity
@Table(name = "trade", uniqueConstraints = {
	@UniqueConstraint(name = "uk_trade_order_id", columnNames = "order_id")
})
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Trade extends BaseEntity {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	/** One trade row per order — DB uniqueness backs Rabbit redelivery / duplicate settle. */
	@Column(name = "order_id", unique = true)
	private Long orderId;

	@Column
	private Long accountId;

	@Column
	private Type orderType;

	@Column
	private Long quantity;

	@Column
	private BigDecimal price;

	@Column
	private LocalDateTime traderDate;

	@Column
	private double charge;

	@Column(nullable = false)
	private boolean trade;

}
