package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.DeliveryHandler
import org.springframework.stereotype.Service

// 받아 둔 webhook을 처리한다. 하지 못한 것은 나중에 다시 한다.
@Service
@ConditionalOnAppMode
class HandleDeliveries(
    private val deliveryHandler: DeliveryHandler,
) {
    fun execute() = deliveryHandler.handleDue()
}
