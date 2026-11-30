package com.example.mockstalk.domain.order.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.mockstalk.domain.order.entity.Order;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long>, OrderRepositoryCustom {

	/** Account id from the persisted order row (not a client-supplied account id alone). */
	@Query("select o.account.id from Order o where o.id = :orderId")
	Optional<Long> findAccountIdByOrderId(@Param("orderId") Long orderId);

	@Query("select o from Order o join fetch o.account left join fetch o.stock where o.id = :orderId")
	Optional<Order> findByIdWithAccount(@Param("orderId") Long orderId);

}
