package io.gewu.platform.packages.admission;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.lifecycle.application.PackageRemovalCoordinator;
import io.gewu.platform.packages.lifecycle.domain.PackageRemovalStore;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.preview.persistence.*;
import java.lang.reflect.*;
import java.nio.file.*;
import org.mybatis.spring.SqlSessionTemplate;

/** 独立协调 JVM 在真实对象删除后、墓碑提交前 halt；不伪造删除应答或数据库终态。 */
public final class RemovalCrashFixture {
  public static void main(String[] args) throws Exception {
    try(var env=new ExternalEnvironment(Path.of(args[0]))){
      var session=new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));var catalog=session.getMapper(InstallationMapper.class);
      var real=new MyBatisPackageRemovalStore(session.getMapper(PackageRemovalMapper.class),catalog,env.mapper,env.tx);
      var cut=(PackageRemovalStore)Proxy.newProxyInstance(PackageRemovalStore.class.getClassLoader(),new Class<?>[]{PackageRemovalStore.class},(proxy,method,values)->{
        if(method.getName().equals("complete")){Files.writeString(Path.of(args[4]),"deleted-before-tombstone");Runtime.getRuntime().halt(66);}
        try{return method.invoke(real,values);}catch(InvocationTargetException failure){throw failure.getCause();}
      });
      new PackageRemovalCoordinator(cut,new MyBatisPreviewGrantStore(session.getMapper(PreviewGrantMapper.class),catalog,env.mapper,env.tx),env.objects)
          .advance(new Scope(args[1],args[2]),args[3]);
      throw new IllegalStateException("crash point not reached");
    }
  }
}
