package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.StageExchange.Delivery;
import io.gewu.platform.control.domain.StageExchange.Lane;
import io.gewu.platform.control.domain.StageExchange.RevisionHead;
import io.gewu.platform.control.domain.StageExchange.Terminal;
import io.gewu.platform.control.domain.StageExchange.Publication;
import io.gewu.platform.control.domain.StageExchange.TerminalPublication;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface StageExchangeMapper {
  Lane lane(@Param("operation") String operation, @Param("exchange") String exchange);
  List<Lane> lanes(@Param("operation") String operation);
  int insertLane(Lane lane);
  int updateLane(@Param("before") Lane before, @Param("after") Lane after);

  Delivery at(@Param("operation") String operation, @Param("exchange") String exchange, @Param("position") long position);
  Delivery byId(@Param("operation") String operation, @Param("delivery") String delivery);
  List<Delivery> deliveries(@Param("operation") String operation);
  List<Delivery> edgeDeliveries(@Param("operation") String operation, @Param("exchange") String exchange);
  List<Delivery> deliveryPrefix(@Param("operation") String operation, @Param("exchange") String exchange,
      @Param("after") long after, @Param("limit") int limit);
  int insertDelivery(Delivery delivery);

  RevisionHead revision(@Param("operation") String operation, @Param("exchange") String exchange, @Param("key") String key);
  int saveRevision(RevisionHead revision);

  int insertTerminal(Terminal terminal);

  int insertPublication(Publication publication);
  Publication publication(@Param("operation") String operation, @Param("stage") String stage, @Param("cause") String cause);
  List<Publication> publications(@Param("operation") String operation);

  int insertTerminalPublication(TerminalPublication publication);
  TerminalPublication terminalForExchange(@Param("operation") String operation, @Param("exchange") String exchange);
  List<TerminalPublication> terminalPublications(@Param("operation") String operation);
}
